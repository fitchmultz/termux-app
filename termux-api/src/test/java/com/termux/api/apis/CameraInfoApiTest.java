package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;
import android.util.SizeF;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.util.ReflectionHelpers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    BlockingLocalSocketShadow.class,
    CameraInfoApiTest.CameraHal.class,
    CameraInfoApiTest.NonJpegStreamMap.class
})
public class CameraInfoApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    @Test public void cameraKeepsLaterCamerasAndHandlesSparseAndNonFiniteMetadata() throws Exception {
        CameraHal hal = Shadow.extract(app.getSystemService(Context.CAMERA_SERVICE));
        hal.cameras.put("disconnected", null);
        hal.cameras.put("sparse", ShadowCameraCharacteristics.newCameraCharacteristics());
        CameraCharacteristics external = ShadowCameraCharacteristics.newCameraCharacteristics();
        ShadowCameraCharacteristics metadata = Shadow.extract(external);
        metadata.set(CameraCharacteristics.LENS_FACING, CameraMetadata.LENS_FACING_EXTERNAL);
        metadata.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, Shadow.newInstanceOf(StreamConfigurationMap.class));
        metadata.set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[]{4.5f, Float.NaN, Float.NEGATIVE_INFINITY});
        SizeF physicalSize = new SizeF(5f, 6f);
        ReflectionHelpers.setField(physicalSize, "mWidth", Float.POSITIVE_INFINITY);
        metadata.set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, physicalSize);
        hal.cameras.put("external", external);

        JSONArray cameras = new JSONArray(camera(app));
        assertEquals(2, cameras.length());
        JSONObject sparse = cameras.getJSONObject(0);
        assertEquals("sparse", sparse.getString("id"));
        assertEquals(JSONObject.NULL, sparse.get("facing"));
        assertEquals(JSONObject.NULL, sparse.get("physical_size"));
        for (String field : List.of("jpeg_output_sizes", "focal_lengths", "auto_exposure_modes", "capabilities")) {
            assertEquals(field, 0, sparse.getJSONArray(field).length());
        }
        JSONObject usable = cameras.getJSONObject(1);
        assertEquals("external", usable.getString("facing"));
        assertEquals(0, usable.getJSONArray("jpeg_output_sizes").length());
        assertEquals("[4.5,null,null]", usable.getJSONArray("focal_lengths").toString());
        assertEquals(JSONObject.NULL, usable.getJSONObject("physical_size").get("width"));
        assertEquals(6, usable.getJSONObject("physical_size").getDouble("height"), 0);
        assertTrue(new JSONObject(camera(HardwareApiResult.withoutService(app, Context.CAMERA_SERVICE))).has("API_ERROR"));
    }

    private String camera(Context context) throws Exception {
        return HardwareApiResult.run(new Intent(), intent -> CameraInfoAPI.onReceive(receiver, context, intent));
    }

    @Implements(CameraManager.class)
    public static class CameraHal {
        final Map<String, CameraCharacteristics> cameras = new LinkedHashMap<>();

        @Implementation protected String[] getCameraIdList() {
            return cameras.keySet().toArray(new String[0]);
        }

        @Implementation protected CameraCharacteristics getCameraCharacteristics(String id) throws CameraAccessException {
            CameraCharacteristics metadata = cameras.get(id);
            if (metadata == null) {
                throw new CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED);
            }
            return metadata;
        }
    }

    @Implements(StreamConfigurationMap.class)
    public static class NonJpegStreamMap {
        @Implementation protected Size[] getOutputSizes(int format) {
            return null;
        }
    }
}
