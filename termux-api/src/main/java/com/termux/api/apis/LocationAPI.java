package com.termux.api.apis;

import android.Manifest;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.JsonWriter;

import androidx.annotation.RequiresPermission;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class LocationAPI {

    private static final String LOG_TAG = "LocationAPI";

    private static final String REQUEST_LAST_KNOWN = "last";
    private static final String REQUEST_ONCE = "once";
    private static final String REQUEST_UPDATES = "updates";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        Intent serviceIntent = new Intent(context, LocationService.class);
        serviceIntent.setAction(intent.getAction());
        Bundle extras = intent.getExtras();
        if (extras != null)
            serviceIntent.putExtras(extras);
        context.startService(serviceIntent);
    }


    public static class LocationService extends Service {

        protected static final String LOG_TAG = "LocationService";

        private final Object stateLock = new Object();
        private final Set<LocationMonitorStore> monitors = new HashSet<>();
        private boolean destroyed;
        private int activeRequests = 0;
        private int latestStartId = -1;

        public LocationService() {
            super();
        }

        protected void finishRequest() {
            synchronized (stateLock) {
                if (activeRequests > 0) {
                    activeRequests--;
                }
                if (activeRequests == 0 && !destroyed) {
                    if (latestStartId >= 0) {
                        stopSelfResult(latestStartId);
                    } else {
                        stopSelf();
                    }
                }
            }
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        public void onCreate() {
            Logger.logDebug(LOG_TAG, "onCreate");

            super.onCreate();
        }

        protected HandlerThread createLocationThread() {
            return new HandlerThread("BackgroundLocationThread");
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            Logger.logDebug(LOG_TAG, "onStartCommand");

            synchronized (stateLock) {
                latestStartId = startId;
                activeRequests++;
            }

            if (intent == null) {
                finishRequest();
                return Service.START_NOT_STICKY;
            }

            ResultReturner.returnData(this, intent, new ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws Exception {
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                            != PackageManager.PERMISSION_GRANTED) {
                        writeError(out, "Location permission not granted");
                        return;
                    }
                    writeLocationResult(out, intent);
                }
            }, this::finishRequest);
            return Service.START_NOT_STICKY;
        }

        @RequiresPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        private void writeLocationResult(JsonWriter out, Intent intent) throws IOException {
            LocationManager manager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (manager == null) {
                writeError(out, "Location service unavailable");
                return;
            }

            // Background location must be granted separately in Android Settings.
            if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                writeError(out, "Background location permission not granted." +
                    " Grant it manually from Android Settings -> Apps -> " + TermuxConstants.TERMUX_API_APP_NAME + " -> Permissions -> Location -> Allow all the time");
                return;
            }

            String provider = intent.getStringExtra("provider");
            if (provider == null) {
                provider = LocationManager.GPS_PROVIDER;
            }
            if (!provider.equals(LocationManager.GPS_PROVIDER) && !provider.equals(LocationManager.NETWORK_PROVIDER)
                    && !provider.equals(LocationManager.PASSIVE_PROVIDER)) {
                writeError(out, "Unsupported provider '" + provider + "' - only '" + LocationManager.GPS_PROVIDER + "', '"
                    + LocationManager.NETWORK_PROVIDER + "' and '" + LocationManager.PASSIVE_PROVIDER + "' supported");
                return;
            }

            String request = intent.getStringExtra("request");
            if (request == null) {
                request = REQUEST_ONCE;
            }
            switch (request) {
                case REQUEST_LAST_KNOWN -> locationToJson(manager.getLastKnownLocation(provider), out);
                case REQUEST_ONCE, REQUEST_UPDATES -> monitorLocation(out, manager, provider, request);
                default -> writeError(out, "Unsupported request '" + request + "' - only '" + REQUEST_LAST_KNOWN
                    + "', '" + REQUEST_ONCE + "' and '" + REQUEST_UPDATES + "' supported");
            }
        }

        protected long locationTimeoutMillis() {
            return 30_000;
        }

        @RequiresPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        private void monitorLocation(JsonWriter out, LocationManager manager, String provider, String request) throws IOException {
            LocationMonitorStore monitor = new LocationMonitorStore(createLocationThread(),
                REQUEST_ONCE.equals(request));
            LocationListener listener = location -> {
                synchronized (out) {
                    if (monitor.finished || (REQUEST_ONCE.equals(request) && monitor.responseReceived)) {
                        return;
                    }
                    try {
                        if (REQUEST_UPDATES.equals(request) && !monitor.responseReceived) {
                            out.beginArray();
                        }
                        monitor.responseReceived = true;
                        locationToJson(location, out);
                        out.flush();
                    } catch (IOException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Writing location JSON", e);
                    } finally {
                        if (REQUEST_ONCE.equals(request)) {
                            monitor.latch.countDown();
                        }
                    }
                }
            };

            Handler handler;
            synchronized (stateLock) {
                if (destroyed) {
                    handler = null;
                } else {
                    monitor.thread.start();
                    handler = new Handler(monitor.thread.getLooper());
                    monitors.add(monitor);
                }
            }
            if (handler == null) {
                writeError(out, "Location service stopped");
                return;
            }

            String requestError = null;
            try {
                try {
                    if (monitor.signal != null) {
                        manager.getCurrentLocation(provider, monitor.signal, handler::post, listener::onLocationChanged);
                    } else {
                        manager.requestLocationUpdates(provider, 5000, 1.f, listener, handler.getLooper());
                    }
                } catch (RuntimeException e) {
                    requestError = "Failed to request location:\n" + Logger.getStackTraceString(e);
                }
                if (requestError == null) {
                    monitor.latch.await(locationTimeoutMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    synchronized (out) {
                        monitor.finished = true;
                        if (REQUEST_UPDATES.equals(request) && monitor.responseReceived) {
                            out.endArray();
                        } else if (!monitor.responseReceived) {
                            if (requestError != null) {
                                writeError(out, requestError);
                            } else if (REQUEST_UPDATES.equals(request)) {
                                out.beginArray().endArray();
                            } else {
                                writeError(out, "Timed out waiting for location");
                            }
                        }
                    }
                } finally {
                    try {
                        if (monitor.signal != null) {
                            cancelCurrentLocation(monitor.signal);
                        } else {
                            manager.removeUpdates(listener);
                        }
                    } catch (RuntimeException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to remove location updates", e);
                    } finally {
                        monitor.thread.quitSafely();
                        synchronized (stateLock) {
                            monitors.remove(monitor);
                        }
                    }
                }
            }
        }

        private static class LocationMonitorStore {
            final CountDownLatch latch = new CountDownLatch(1);
            final HandlerThread thread;
            final CancellationSignal signal;
            // Guarded by the request's JsonWriter monitor.
            boolean responseReceived;
            boolean finished;

            LocationMonitorStore(HandlerThread thread, boolean currentLocation) {
                this.thread = thread;
                signal = currentLocation ? new CancellationSignal() : null;
            }
        }

        private static void cancelCurrentLocation(CancellationSignal signal) {
            try {
                signal.cancel();
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to cancel current location", e);
            }
        }

        @Override
        public void onDestroy() {
            Logger.logDebug(LOG_TAG, "onDestroy");

            List<LocationMonitorStore> active;
            synchronized (stateLock) {
                destroyed = true;
                active = List.copyOf(monitors);
            }
            for (LocationMonitorStore monitor : active) {
                monitor.thread.quit();
                monitor.latch.countDown();
            }
            for (LocationMonitorStore monitor : active) {
                if (monitor.signal != null) {
                    cancelCurrentLocation(monitor.signal);
                }
            }
            super.onDestroy();
        }

    }

    private static void writeError(JsonWriter out, String message) throws IOException {
        out.beginObject().name("API_ERROR").value(message).endObject();
    }

    private static void putFiniteDouble(JsonWriter out, String name, double value) throws IOException {
        out.name(name);
        if (Double.isFinite(value)) {
            out.value(value);
        } else {
            out.nullValue();
        }
    }

    static void locationToJson(Location lastKnownLocation, JsonWriter out) throws IOException {
        if (lastKnownLocation == null) {
            writeError(out, "Failed to get location");
            return;
        }
        out.beginObject();
        putFiniteDouble(out, "latitude", lastKnownLocation.getLatitude());
        putFiniteDouble(out, "longitude", lastKnownLocation.getLongitude());
        putFiniteDouble(out, "altitude", lastKnownLocation.getAltitude());
        putFiniteDouble(out, "accuracy", lastKnownLocation.getAccuracy());
        putFiniteDouble(out, "vertical_accuracy", lastKnownLocation.getVerticalAccuracyMeters());
        putFiniteDouble(out, "bearing", lastKnownLocation.getBearing());
        putFiniteDouble(out, "speed", lastKnownLocation.getSpeed());
        long elapsedMs = (SystemClock.elapsedRealtimeNanos() - lastKnownLocation.getElapsedRealtimeNanos()) / 1000000;
        out.name("elapsedMs").value(elapsedMs);
        out.name("provider").value(lastKnownLocation.getProvider());
        out.endObject();
    }

}
