package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.JsonWriter;
import android.util.Size;
import android.util.SizeF;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;

import java.io.IOException;

public class CameraInfoAPI {

    private static final String LOG_TAG = "CameraInfoAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                final CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
                if (manager == null) {
                    out.beginObject().name("API_ERROR").value("Camera service unavailable").endObject();
                    return;
                }

                String[] cameraIds;
                try {
                    cameraIds = manager.getCameraIdList();
                } catch (CameraAccessException e) {
                    out.beginObject().name("API_ERROR").value("Failed to list cameras: " + e.getMessage()).endObject();
                    return;
                }
                out.beginArray();
                for (String cameraId : cameraIds) {
                    CameraCharacteristics camera;
                    try {
                        camera = manager.getCameraCharacteristics(cameraId);
                    } catch (CameraAccessException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read camera " + cameraId, e);
                        continue;
                    }
                    out.beginObject();
                    out.name("id").value(cameraId);

                    out.name("facing");
                    Integer lensFacing = camera.get(CameraCharacteristics.LENS_FACING);
                    switch (lensFacing) {
                        case null -> out.nullValue();
                        case CameraMetadata.LENS_FACING_FRONT -> out.value("front");
                        case CameraMetadata.LENS_FACING_BACK -> out.value("back");
                        case CameraMetadata.LENS_FACING_EXTERNAL -> out.value("external");
                        default -> out.value(lensFacing);
                    }

                    StreamConfigurationMap map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] jpegSizes = map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
                    out.name("jpeg_output_sizes").beginArray();
                    if (jpegSizes != null) {
                        for (Size size : jpegSizes) {
                            if (size != null) {
                                out.beginObject().name("width").value(size.getWidth()).name("height").value(size.getHeight()).endObject();
                            }
                        }
                    }
                    out.endArray();

                    out.name("focal_lengths").beginArray();
                    float[] focalLengths = camera.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                    if (focalLengths != null) {
                        for (float focalLength : focalLengths) {
                            writeFiniteFloat(out, focalLength);
                        }
                    }
                    out.endArray();

                    out.name("auto_exposure_modes").beginArray();
                    int[] modes = camera.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
                    if (modes != null) {
                        for (int mode : modes) {
                            switch (mode) {
                                case CameraMetadata.CONTROL_AE_MODE_OFF -> out.value("CONTROL_AE_MODE_OFF");
                                case CameraMetadata.CONTROL_AE_MODE_ON -> out.value("CONTROL_AE_MODE_ON");
                                case CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH -> out.value("CONTROL_AE_MODE_ON_ALWAYS_FLASH");
                                case CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH -> out.value("CONTROL_AE_MODE_ON_AUTO_FLASH");
                                case CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE -> out.value("CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE");
                                case CameraMetadata.CONTROL_AE_MODE_ON_EXTERNAL_FLASH -> out.value("CONTROL_AE_MODE_ON_EXTERNAL_FLASH");
                                default -> out.value(mode);
                            }
                        }
                    }
                    out.endArray();

                    SizeF physicalSize = camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                    out.name("physical_size");
                    if (physicalSize == null) {
                        out.nullValue();
                    } else {
                        out.beginObject().name("width");
                        writeFiniteFloat(out, physicalSize.getWidth());
                        out.name("height");
                        writeFiniteFloat(out, physicalSize.getHeight());
                        out.endObject();
                    }

                    out.name("capabilities").beginArray();
                    int[] capabilities = camera.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                    if (capabilities != null) {
                        for (int capability : capabilities) {
                            switch (capability) {
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> out.value("backward_compatible");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> out.value("burst_capture");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> out.value("constrained_high_speed_video");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> out.value("depth_output");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> out.value("logical_multi_camera");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> out.value("manual_post_processing");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> out.value("manual_sensor");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> out.value("monochrome");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> out.value("motion_tracking");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> out.value("private_reprocessing");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> out.value("raw");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> out.value("read_sensor_settings");
                                case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> out.value("yuv_reprocessing");
                                default -> out.value(capability);
                            }
                        }
                    }
                    out.endArray();

                    out.endObject();
                }
                out.endArray();
            }
        });
    }

    private static void writeFiniteFloat(JsonWriter out, float value) throws IOException {
        if (Float.isFinite(value)) {
            out.value(value);
        } else {
            out.nullValue();
        }
    }
}
