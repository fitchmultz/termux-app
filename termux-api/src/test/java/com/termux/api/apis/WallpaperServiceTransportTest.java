package com.termux.api.apis;

import android.app.Application;
import android.content.Intent;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.apis.LocationServiceTransportTest.CountingServiceShadow;
import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class,
    shadows = {BlockingLocalSocketShadow.class, CountingServiceShadow.class})
public class WallpaperServiceTransportTest {

    @After
    public void resetSockets() {
        BlockingLocalSocketShadow.reset();
        CountingServiceShadow.stopSelfResultCalls.set(0);
    }

    public static class InstrumentedWallpaperService extends WallpaperAPI.WallpaperService {
        final CountDownLatch stoppedLatch = new CountDownLatch(1);

        @Override
        protected void finishRequest() {
            super.finishRequest();
            if (shadowOf(this).isStoppedBySelf()) {
                stoppedLatch.countDown();
            }
        }
    }

    @Test
    public void wallpaperServiceStopsSelfOnceWhenProductionConnectFails() throws Exception {
        BlockingLocalSocketShadow.failOnConnect = true;
        var controller = Robolectric.buildService(InstrumentedWallpaperService.class).create();
        try {
            InstrumentedWallpaperService service = controller.get();
            service.onStartCommand(fileRequest("wp-connect-failure"), 0, 1);
            assertTrue("Production ResultReturner must stop WallpaperService after connect failure",
                service.stoppedLatch.await(3, TimeUnit.SECONDS));
            assertTrue(BlockingLocalSocketShadow.awaitClose("wp-connect-failure", 3, TimeUnit.SECONDS));
            drainCoordinator(service);
            assertEquals(1, CountingServiceShadow.stopSelfResultCalls.get());
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void wallpaperBlockedResultTransportDoesNotBlockSubsequentRequestAndDelaysStop() throws Exception {
        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch release1 = new CountDownLatch(1);
        CountDownLatch entered2 = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("wp-blocked-1", entered1);
        BlockingLocalSocketShadow.releaseConnectBySocket.put("wp-blocked-1", release1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("wp-fast-2", entered2);

        InstrumentedWallpaperService service = Robolectric.buildService(InstrumentedWallpaperService.class)
            .create().get();
        try {
            service.onStartCommand(fileRequest("wp-blocked-1"), 0, 1);

            assertTrue("Request 1 must reach result transport connect()",
                entered1.await(3, TimeUnit.SECONDS));

            // Enqueue Request 2 while Request 1's result transport socket is blocked.
            service.onStartCommand(fileRequest("wp-fast-2"), 0, 2);

            assertTrue("Request 2 must NOT be head-of-line blocked by Request 1's stalled result socket",
                entered2.await(3, TimeUnit.SECONDS));
            assertTrue("Request 2 transport socket must close cleanly",
                BlockingLocalSocketShadow.awaitClose("wp-fast-2", 3, TimeUnit.SECONDS));

            assertFalse("Service must stay alive while Request 1's result transport is still in flight",
                shadowOf(service).isStoppedBySelf());

            // Now unblock Request 1's transport -> service must stop exactly once after all transports finish.
            release1.countDown();
            assertTrue("Request 1 transport socket must close cleanly",
                BlockingLocalSocketShadow.awaitClose("wp-blocked-1", 3, TimeUnit.SECONDS));
            assertTrue("WallpaperService must finish after all transports settle",
                service.stoppedLatch.await(3, TimeUnit.SECONDS));

            drainCoordinator(service);
            assertEquals("WallpaperService must call stopSelfResult exactly once",
                1, CountingServiceShadow.stopSelfResultCalls.get());
        } finally {
            release1.countDown();
            service.onDestroy();
        }
    }

    @Test
    public void failedResultWorkerStartupDoesNotFinishAnotherRequest() throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch workerStartupFailed = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("wp-held", connected);
        BlockingLocalSocketShadow.releaseConnectBySocket.put("wp-held", release);
        ExecutorService original = ReflectionHelpers.getStaticField(ResultReturner.class, "resultExecutor");
        ExecutorService unavailable = new ThreadPoolExecutor(0, 1, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                workerStartupFailed.countDown();
                throw new OutOfMemoryError("simulated native thread allocation failure");
            });

        var controller = Robolectric.buildService(InstrumentedWallpaperService.class).create();
        try {
            InstrumentedWallpaperService service = controller.get();
            service.onStartCommand(fileRequest("wp-held"), 0, 1);
            assertTrue(connected.await(3, TimeUnit.SECONDS));

            ReflectionHelpers.setStaticField(ResultReturner.class, "resultExecutor", unavailable);
            service.onStartCommand(fileRequest("wp-worker-start-failure"), 0, 2);
            assertTrue(workerStartupFailed.await(3, TimeUnit.SECONDS));
            drainCoordinator(service);

            assertFalse("Request 1 is still waiting for its result socket", shadowOf(service).isStoppedBySelf());
            release.countDown();
            assertTrue(service.stoppedLatch.await(3, TimeUnit.SECONDS));
            assertEquals("The service must stop once, after request 1 settles",
                1, CountingServiceShadow.stopSelfResultCalls.get());
        } finally {
            release.countDown();
            ReflectionHelpers.setStaticField(ResultReturner.class, "resultExecutor", original);
            unavailable.shutdownNow();
            controller.destroy();
        }
    }

    private static Intent fileRequest(String socket) {
        return new Intent().putExtra("file", "").putExtra("socket_output", socket);
    }

    private static void drainCoordinator(WallpaperAPI.WallpaperService service) throws Exception {
        ExecutorService coordinator = ReflectionHelpers.getField(service, "coordinatorExecutor");
        coordinator.submit(() -> {}).get(3, TimeUnit.SECONDS);
    }
}
