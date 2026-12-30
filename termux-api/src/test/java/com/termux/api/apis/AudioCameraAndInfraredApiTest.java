package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.hardware.ConsumerIrManager;
import android.hardware.ConsumerIrManager.CarrierFrequencyRange;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Size;
import android.util.SizeF;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.util.ResultReturner;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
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
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowAudioTrack;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.reflector.Reflector.reflector;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    BlockingLocalSocketShadow.class, AudioCameraAndInfraredApiTest.TrackBuilderHal.class,
    AudioCameraAndInfraredApiTest.TrackHal.class, AudioCameraAndInfraredApiTest.CameraHal.class,
    AudioCameraAndInfraredApiTest.NonJpegStreamMap.class, AudioCameraAndInfraredApiTest.IrHal.class
})
public class AudioCameraAndInfraredApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @Before public void setUp() {
        ResultReturner.setContext(app);
        TrackBuilderHal.created.clear();
    }

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    @Test public void audioProbesOffCallerThreadAndReleasesUnusableTrackBeforeProbingOtherModes() throws Exception {
        Thread caller = Thread.currentThread();
        Context wrapped = new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                assertNotSame("Hardware probing must not happen in the receiver", caller, Thread.currentThread());
                return super.getSystemService(name);
            }
        };
        JSONObject audio = audio(wrapped);
        assertEquals(48000, audio.getInt("AUDIOTRACK_SAMPLE_RATE"));
        assertEquals(256, audio.getInt("AUDIOTRACK_BUFFER_SIZE_IN_FRAMES"));
        assertFalse(audio.has("AUDIOTRACK_SAMPLE_RATE_LOW_LATENCY"));
        assertFalse(audio.has("AUDIOTRACK_BUFFER_SIZE_IN_FRAMES_LOW_LATENCY"));
        assertEquals(512, audio.getInt("AUDIOTRACK_BUFFER_SIZE_IN_FRAMES_POWER_SAVING"));
        assertEquals(List.of(AudioTrack.PERFORMANCE_MODE_NONE, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY,
            AudioTrack.PERFORMANCE_MODE_POWER_SAVING), TrackBuilderHal.created.stream().map(track -> track.mode).toList());
        for (TrackHal track : TrackBuilderHal.created) {
            assertNotSame(caller, track.constructionThread);
            assertTrue("Every created track must be released, including the failing low-latency track", track.released);
        }
        assertTrue(audio(HardwareApiResult.withoutService(app, Context.AUDIO_SERVICE)).has("API_ERROR"));
    }

    @Test public void audioRecognizesBluetoothWiredAndUsbOutputsWithoutCountingInputDevices() throws Exception {
        var hal = shadowOf(app.getSystemService(AudioManager.class));
        hal.setInputDevices(List.of(device(AudioDeviceInfo.TYPE_USB_DEVICE)));
        for (int type : List.of(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_BROADCAST)) {
            hal.setOutputDevices(List.of(device(type)));
            JSONObject audio = audio(app);
            assertTrue("Bluetooth output type " + type, audio.getBoolean("BLUETOOTH_A2DP_IS_ON"));
            assertFalse(audio.getBoolean("WIREDHEADSET_IS_CONNECTED"));
        }
        for (int type : List.of(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY)) {
            hal.setOutputDevices(List.of(device(type)));
            JSONObject audio = audio(app);
            assertFalse(audio.getBoolean("BLUETOOTH_A2DP_IS_ON"));
            assertTrue("Wired output type " + type, audio.getBoolean("WIREDHEADSET_IS_CONNECTED"));
        }
        hal.setOutputDevices(List.of(device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)));
        JSONObject speaker = audio(app);
        assertFalse(speaker.getBoolean("BLUETOOTH_A2DP_IS_ON"));
        assertFalse(speaker.getBoolean("WIREDHEADSET_IS_CONNECTED"));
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

    @Test public void infraredReportsMissingServiceAndSkipsNullCarrierRanges() throws Exception {
        Context missing = HardwareApiResult.withoutService(app, Context.CONSUMER_IR_SERVICE);
        assertTrue(new JSONObject(frequencies(missing)).has("API_ERROR"));
        assertTrue(transmit(missing, 38000, 100).has("API_ERROR"));

        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        hal.ranges = new CarrierFrequencyRange[]{null, manager.new CarrierFrequencyRange(36000, 40000)};
        Context context = infraredContext(manager);
        JSONArray ranges = new JSONArray(frequencies(context));
        assertEquals(1, ranges.length());
        assertEquals(36000, ranges.getJSONObject(0).getInt("min"));
        assertEquals(40000, ranges.getJSONObject(0).getInt("max"));
        hal.ranges = null;
        assertTrue(new JSONObject(frequencies(context)).has("API_ERROR"));
        hal.failure = new UnsupportedOperationException("carrier frequencies unavailable");
        assertTrue(new JSONObject(frequencies(context)).getString("API_ERROR").contains("carrier frequencies unavailable"));
    }

    @Test public void infraredValidatesFrequencySlicesAndTotalBeforeCallingTheTransmitter() throws Exception {
        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        Context context = infraredContext(manager);
        assertTrue(transmit(context, 0, 100).has("API_ERROR"));
        assertTrue(transmit(context, -35, 100).has("API_ERROR"));
        assertTrue(transmit(context, 38000).has("API_ERROR"));
        assertTrue(transmit(context, 38000, 10, 0).has("API_ERROR"));
        assertTrue(transmit(context, 38000, 10, -1).has("API_ERROR"));
        assertTrue(transmit(context, 38000, 1_500_000, 500_001).has("API_ERROR"));
        assertTrue(transmit(context, 38000, Integer.MAX_VALUE, Integer.MAX_VALUE).has("API_ERROR"));
        assertEquals(0, hal.transmissions);

        assertEquals(0, transmit(context, 38000, 1_500_000, 500_000).length());
        assertEquals(1, hal.transmissions);
        assertEquals(38000, hal.lastCarrierFrequency);
        assertArrayEquals(new int[]{1_500_000, 500_000}, hal.lastPattern);
    }

    @Test public void infraredReportsHalExceptionsAsCliErrors() throws Exception {
        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        Context context = infraredContext(manager);
        for (RuntimeException failure : List.of(new UnsupportedOperationException("no HAL"),
                new IllegalArgumentException("unsupported carrier"), new SecurityException("IR permission denied"))) {
            hal.failure = failure;
            assertTrue(transmit(context, 38000, 100).getString("API_ERROR").contains(failure.getMessage()));
        }
        assertEquals(3, hal.transmissions);
    }

    private JSONObject audio(Context context) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent(), intent -> AudioAPI.onReceive(receiver, context, intent)));
    }

    private String camera(Context context) throws Exception {
        return HardwareApiResult.run(new Intent(), intent -> CameraInfoAPI.onReceive(receiver, context, intent));
    }

    private String frequencies(Context context) throws Exception {
        return HardwareApiResult.run(new Intent(), intent -> InfraredAPI.onReceiveCarrierFrequency(receiver, context, intent));
    }

    private JSONObject transmit(Context context, int frequency, int... pattern) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent().putExtra("frequency", frequency).putExtra("pattern", pattern),
            intent -> InfraredAPI.onReceiveTransmit(receiver, context, intent)));
    }

    private Context infraredContext(ConsumerIrManager manager) {
        return new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                return CONSUMER_IR_SERVICE.equals(name) ? manager : super.getSystemService(name);
            }
        };
    }

    private static AudioDeviceInfo device(int type) {
        return AudioDeviceInfoBuilder.newBuilder().setType(type).build();
    }

    @Implements(AudioTrack.Builder.class)
    public static class TrackBuilderHal {
        static final List<TrackHal> created = new ArrayList<>();
        @RealObject AudioTrack.Builder builder;

        @Implementation protected AudioTrack build() {
            AudioTrack track = reflector(DirectTrackBuilder.class, builder).build();
            TrackHal hal = Shadow.extract(track);
            hal.mode = ReflectionHelpers.getField(builder, "mPerformanceMode");
            hal.constructionThread = Thread.currentThread();
            created.add(hal);
            return track;
        }
    }

    @ForType(AudioTrack.Builder.class)
    interface DirectTrackBuilder {
        @Direct AudioTrack build();
    }

    @Implements(AudioTrack.class)
    public static class TrackHal extends ShadowAudioTrack {
        int mode;
        Thread constructionThread;
        boolean released;

        @Implementation protected int getSampleRate() {
            return 48000;
        }

        @Implementation protected int getBufferSizeInFrames() {
            return switch (mode) {
                case AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> throw new IllegalStateException("low latency unavailable after allocation");
                case AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> 512;
                default -> 256;
            };
        }

        @Implementation protected void release() {
            released = true;
        }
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

    @Implements(ConsumerIrManager.class)
    public static class IrHal {
        CarrierFrequencyRange[] ranges;
        RuntimeException failure;
        int transmissions;
        int lastCarrierFrequency;
        int[] lastPattern;

        @Implementation protected boolean hasIrEmitter() {
            return true;
        }

        @Implementation protected CarrierFrequencyRange[] getCarrierFrequencies() {
            if (failure != null) {
                throw failure;
            }
            return ranges;
        }

        @Implementation protected void transmit(int frequency, int[] pattern) {
            transmissions++;
            if (failure != null) {
                throw failure;
            }
            lastCarrierFrequency = frequency;
            lastPattern = pattern.clone();
        }
    }
}
