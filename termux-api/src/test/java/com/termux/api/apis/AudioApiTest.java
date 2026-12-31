package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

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
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.reflector.Reflector.reflector;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    BlockingLocalSocketShadow.class,
    AudioApiTest.TrackBuilderHal.class,
    AudioApiTest.TrackHal.class
})
public class AudioApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @Before public void setUp() {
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

    private JSONObject audio(Context context) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent(), intent -> AudioAPI.onReceive(receiver, context, intent)));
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
}
