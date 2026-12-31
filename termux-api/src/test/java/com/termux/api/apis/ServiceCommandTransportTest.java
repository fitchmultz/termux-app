package com.termux.api.apis;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.media.MediaPlayer;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class ServiceCommandTransportTest {

    @After
    public void tearDown() {
        BlockingLocalSocketShadow.reset();
        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();
    }

    public static class SensorService extends SensorAPI.SensorReaderService {
        final AtomicInteger finished = new AtomicInteger();
        final CountDownLatch completion = new CountDownLatch(1);

        @Override
        protected void onCommandTransportFinished() {
            finished.incrementAndGet();
            super.onCommandTransportFinished();
            completion.countDown();
        }
    }

    public static class MediaService extends MediaPlayerAPI.MediaPlayerService {
        final AtomicInteger finished = new AtomicInteger();
        final CountDownLatch completion = new CountDownLatch(1);

        @Override
        protected void onCommandTransportFinished() {
            finished.incrementAndGet();
            super.onCommandTransportFinished();
            completion.countDown();
        }
    }

    @Test
    public void oneShotCommandsWaitForSuccessfulOrFailedResultTransport() throws Exception {
        var sensor = Robolectric.buildService(SensorService.class).create();
        try {
            assertWaitsForTransport(sensor.get(), "list", false,
                sensor.get().finished, sensor.get().completion);
        } finally {
            sensor.destroy();
        }

        var media = Robolectric.buildService(MediaService.class).create();
        try {
            assertWaitsForTransport(media.get(), "info", true,
                media.get().finished, media.get().completion);
        } finally {
            media.destroy();
        }
    }

    private static void assertWaitsForTransport(Service service, String action, boolean rejectConnection,
            AtomicInteger finished, CountDownLatch completion) throws Exception {
        String socket = "delayed-" + action;
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put(socket, entered);
        BlockingLocalSocketShadow.releaseConnectBySocket.put(socket, release);
        BlockingLocalSocketShadow.failOnConnect = rejectConnection;
        service.onStartCommand(new Intent(action).putExtra("socket_output", socket), 0, 1);

        try {
            assertTrue(action, entered.await(3, TimeUnit.SECONDS));
            assertFalse(action + " must wait for its result transport", shadowOf(service).isStoppedBySelf());
            release.countDown();
            assertTrue(action, completion.await(3, TimeUnit.SECONDS));
            assertTrue(action, BlockingLocalSocketShadow.awaitClose(socket, 3, TimeUnit.SECONDS));
            assertEquals(action, 1, finished.get());
            assertTrue(action + " must stop after its result transport", shadowOf(service).isStoppedBySelf());
        } finally {
            release.countDown();
            completion.await(3, TimeUnit.SECONDS);
        }
    }

    @Test
    public void mediaPlayerReleasesEvenWhenStopThrowsAndStopsOnPlaybackCompletion() {
        AtomicBoolean released = new AtomicBoolean(false);
        MediaPlayer throwingPlayer = new MediaPlayer() {
            @Override
            public void stop() {
                throw new IllegalStateException("stop called in Idle state");
            }

            @Override
            public void release() {
                released.set(true);
            }
        };
        MediaPlayerAPI.MediaPlayerService.mediaPlayer = throwingPlayer;
        MediaPlayerAPI.MediaPlayerService.hasTrack = true;

        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();

        assertTrue("release() must still execute even when stop() throws IllegalStateException", released.get());
        assertNull(MediaPlayerAPI.MediaPlayerService.mediaPlayer);
        assertFalse(MediaPlayerAPI.MediaPlayerService.hasTrack);

        var controller = Robolectric.buildService(MediaPlayerAPI.MediaPlayerService.class).create();
        try {
            MediaPlayerAPI.MediaPlayerService service = controller.get();
            MediaPlayerAPI.MediaPlayerService.hasTrack = true;
            MediaPlayer player = new MediaPlayer();
            try {
                service.onCompletion(player);
            } finally {
                player.release();
            }
            assertFalse(MediaPlayerAPI.MediaPlayerService.hasTrack);
            assertTrue("MediaPlayerService must stop itself on playback completion", shadowOf(service).isStoppedBySelf());
        } finally {
            controller.destroy();
        }
    }
}
