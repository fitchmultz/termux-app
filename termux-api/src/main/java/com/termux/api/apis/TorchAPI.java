package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.widget.Toast;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

public class TorchAPI {
    private static final String LOG_TAG = "TorchAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        boolean enabled = intent.getBooleanExtra("enabled", false);

        try {
            final CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            String torchCameraId = getTorchCameraId(cameraManager);

            if (torchCameraId != null) {
                cameraManager.setTorchMode(torchCameraId, enabled);
            } else {
                Toast.makeText(context, "Torch unavailable on your device", Toast.LENGTH_LONG).show();
            }
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error toggling torch", e);
            ResultReturner.returnData(apiReceiver, context, intent, out ->
                out.println("ERROR: Could not toggle torch: " + e.getMessage()));
            return;
        }
        ResultReturner.noteDone(apiReceiver, context, intent);
    }

    private static String getTorchCameraId(CameraManager cameraManager) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            if (Boolean.TRUE.equals(cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                return id;
            }
        }
        return null;
    }
}
