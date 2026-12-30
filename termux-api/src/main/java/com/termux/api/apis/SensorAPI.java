package com.termux.api.apis;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.IBinder;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;


/**
 * API that allows you to listen to all sensors on device
 */
public class SensorAPI {

    private static final String LOG_TAG = "SensorAPI";

    /**
     * Starts our SensorReader service
     */
    public static void onReceive(final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        Intent serviceIntent = new Intent(context, SensorReaderService.class);
        serviceIntent.setAction(intent.getAction());
        if (intent.getExtras() != null) {
            serviceIntent.putExtras(intent.getExtras());
        }
        context.startService(serviceIntent);
    }


    /**
     * All sensor listening functionality exists in this background service
     */
    public static class SensorReaderService extends Service {

        // indentation for JSON output
        protected static final int INDENTATION = 2;

        protected static final Object STATE_LOCK = new Object();

        protected static SensorManager sensorManager;
        protected static JSONObject sensorReadout;
        protected static SensorOutputWriter outputWriter;
        private static SensorReaderService activeService;

        private int latestStartId = -1;
        private int inFlightCommands = 0;
        private int activeWriters = 0;
        private boolean destroyed = false;

        // prevent concurrent modifications w/ sensor readout
        protected static Semaphore semaphore;

        private static final String LOG_TAG = "SensorReaderService";

        public void onCreate() {
            Logger.logDebug(LOG_TAG, "onCreate");

            super.onCreate();
            synchronized (STATE_LOCK) {
                activeService = this;
                if (sensorReadout == null) {
                    sensorReadout = new JSONObject();
                }
                if (semaphore == null) {
                    semaphore = new Semaphore(1);
                }
            }
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            Logger.logDebug(LOG_TAG, "onStartCommand");

            synchronized (STATE_LOCK) {
                latestStartId = startId;
                inFlightCommands++;
            }

            boolean deferredToTransport = false;
            try {
                if (intent == null) {
                    return Service.START_NOT_STICKY;
                }

                String command = intent.getAction();
                Context context = getApplicationContext();
                SensorManager sensorManager = getSensorManager(context);

                SensorCommandHandler handler = getSensorCommandHandler(command);
                SensorCommandResult result = sensorManager == null && (handler == listHandler || handler == sensorHandler)
                    ? sensorServiceUnavailable()
                    : handler.handle(sensorManager, context, intent);

                if (result.type == ResultType.SINGLE) {
                    // post one-time result now, rather than an active stream, and hold service lifetime
                    // until ResultReturner finishes or fails transport
                    deferredToTransport = true;
                    postSensorCommandResult(context, intent, result, this::onCommandTransportFinished);
                }
                return Service.START_NOT_STICKY;
            } finally {
                if (!deferredToTransport) {
                    onCommandTransportFinished();
                }
            }
        }

        protected void onCommandTransportFinished() {
            synchronized (STATE_LOCK) {
                if (inFlightCommands > 0) {
                    inFlightCommands--;
                }
                if (!destroyed && activeService == this) {
                    stopServiceIfIdleLocked();
                }
            }
        }

        protected static SensorManager getSensorManager(Context context) {
            synchronized (STATE_LOCK) {
                if (sensorManager == null) {
                    sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
                }
                return sensorManager;
            }
        }

        @Override
        public void onDestroy() {
            Logger.logDebug(LOG_TAG, "onDestroy");

            super.onDestroy();
            synchronized (STATE_LOCK) {
                destroyed = true;
                if (activeService == this) {
                    activeService = null;
                }
            }
            cleanup();
        }

        protected static void cleanup() {
            SensorOutputWriter writerToStop;
            synchronized (STATE_LOCK) {
                writerToStop = outputWriter;
                outputWriter = null;
                if (sensorManager != null) {
                    sensorManager.unregisterListener(sensorEventListener);
                    sensorManager = null;
                }
                stopServiceIfIdleLocked();
            }

            if (writerToStop != null) {
                writerToStop.interrupt();
            }
        }

        private static void stopServiceIfIdleLocked() {
            SensorReaderService current = activeService;
            if (outputWriter == null && current != null && !current.destroyed
                    && current.inFlightCommands == 0 && current.activeWriters == 0) {
                if (current.latestStartId >= 0) {
                    current.stopSelfResult(current.latestStartId);
                } else {
                    current.stopSelf();
                }
            }
        }

        static void onWriterFinished(SensorOutputWriter finishedWriter) {
            synchronized (STATE_LOCK) {
                SensorReaderService owner = finishedWriter != null ? finishedWriter.ownerService : null;
                if (owner != null && owner.activeWriters > 0) {
                    owner.activeWriters--;
                }
                if (outputWriter == finishedWriter) {
                    outputWriter = null;
                    if (sensorManager != null) {
                        sensorManager.unregisterListener(sensorEventListener);
                        sensorManager = null;
                    }
                }
                if (owner == null || (!owner.destroyed && activeService == owner)) {
                    stopServiceIfIdleLocked();
                }
            }
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        /**
         * Sensor event listener for reading sensor value updates and storing them
         * in the sensorReadout JSON object
         */
        protected static SensorEventListener sensorEventListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent sensorEvent) {
                if (sensorEvent == null || sensorEvent.sensor == null || sensorEvent.values == null) {
                    return;
                }
                String sensorName = sensorEvent.sensor.getName();
                if (sensorName == null) {
                    return;
                }
                JSONArray sensorValuesArray = new JSONArray();
                JSONObject sensorInfo = new JSONObject();
                try {
                    for (float value : sensorEvent.values) {
                        sensorValuesArray.put(Float.isFinite(value) ? (double) value : JSONObject.NULL);
                    }
                    sensorInfo.put("values", sensorValuesArray);
                } catch (JSONException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "onSensorChanged error", e);
                    return;
                }

                boolean acquired = false;
                try {
                    semaphore.acquire();
                    acquired = true;
                    sensorReadout.put(sensorName, sensorInfo);
                } catch (JSONException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "onSensorChanged error", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (acquired) {
                        semaphore.release();
                    }
                }
            }

            // unused
            @Override
            public void onAccuracyChanged(Sensor sensor, int i) {
            }
        };

        protected static SensorCommandHandler getSensorCommandHandler(final String command) {
            switch (command == null ? "" : command) {
                case "list":
                    return listHandler;
                case "cleanup":
                    return cleanupHandler;
                case "sensors":
                    return sensorHandler;
                default:
                    return (sensorManager, context, intent) -> {
                        SensorCommandResult result = new SensorCommandResult();
                        result.message = "Unknown command: " + command;
                        return result;
                    };
            }
        }

        private void postSensorCommandResult(final Context context, final Intent intent,
                                             final SensorCommandResult result, final Runnable onFinished) {

            ResultReturner.returnData(context, intent, out -> {
                out.append(result.message).append("\n");
                if (result.error != null) {
                    out.append(result.error).append("\n");
                }
                out.flush();
                out.close();
            }, onFinished);
        }


        /*
         * -----
         * Sensor Command Handlers
         * -----
         */

        private static SensorCommandResult sensorServiceUnavailable() {
            SensorCommandResult result = new SensorCommandResult();
            result.error = "Sensor service unavailable";
            return result;
        }

        /**
         * Handler for returning a list of all available sensors
         */
        static SensorCommandHandler listHandler = (sensorManager, context, intent) -> {
            if (sensorManager == null) {
                return sensorServiceUnavailable();
            }
            SensorCommandResult result = new SensorCommandResult();
            JSONArray sensorArray = new JSONArray();
            List<Sensor> sensorList = sensorManager.getSensorList(Sensor.TYPE_ALL);

            try {
                for (int j = 0; j < sensorList.size(); ++j) {
                    Sensor sensor = sensorList.get(j);
                    sensorArray.put(sensor.getName());
                }
                JSONObject output = new JSONObject();
                output.put("sensors", sensorArray);
                result.message = output.toString(INDENTATION);
            } catch (JSONException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "listHandler JSON error", e);
            }
            return result;
        };

        /**
         * Handler for managing cleaning up sensor resources
         */
        static SensorCommandHandler cleanupHandler = new SensorCommandHandler() {
            @Override
            public SensorCommandResult handle(SensorManager sensorManager, Context context, Intent intent) {
                SensorCommandResult result = new SensorCommandResult();

                boolean hadWriter;
                SensorOutputWriter writerToStop;
                synchronized (STATE_LOCK) {
                    hadWriter = outputWriter != null;
                    writerToStop = outputWriter;
                    outputWriter = null;
                    if (SensorReaderService.sensorManager != null) {
                        SensorReaderService.sensorManager.unregisterListener(sensorEventListener);
                        SensorReaderService.sensorManager = null;
                    }
                    if (sensorManager != null) {
                        sensorManager.unregisterListener(sensorEventListener);
                    }
                    stopServiceIfIdleLocked();
                }
                if (writerToStop != null) {
                    writerToStop.interrupt();
                }
                if (hadWriter) {
                    result.message = "Sensor cleanup successful!";
                    Logger.logInfo(LOG_TAG, "Cleanup()");
                } else {
                    result.message = "Sensor cleanup unnecessary";
                }
                return result;
            }
        };

        /**
         * Handler for managing listening to sensors
         */
        static SensorCommandHandler sensorHandler = new SensorCommandHandler() {
            @Override
            public SensorCommandResult handle(SensorManager sensorManager, Context context, Intent intent) {
                if (sensorManager == null) {
                    return sensorServiceUnavailable();
                }
                SensorCommandResult result = new SensorCommandResult();
                result.type = ResultType.CONTINUOUS;

                int delay = intent.getIntExtra("delay", SensorOutputWriter.DEFAULT_DELAY);
                if (delay < 0) {
                    result.type = ResultType.SINGLE;
                    result.error = "Invalid delay: " + delay + " (must be >= 0 ms)";
                    return result;
                }

                SensorOutputWriter writerToStop = null;
                SensorOutputWriter writerToStart = null;
                synchronized (STATE_LOCK) {
                    SensorReaderService.sensorManager = sensorManager;
                    clearSensorValues();

                    // sensor list user passed to us
                    String[] requestedSensors = getUserRequestedSensors(intent);
                    List<Sensor> sensorsToListenTo = getSensorsToListenTo(sensorManager, requestedSensors, intent);

                    if (sensorsToListenTo.isEmpty()) {
                        writerToStop = outputWriter;
                        outputWriter = null;
                        result.message = "No valid sensors were registered!";
                        result.type = ResultType.SINGLE;
                    } else {
                        writerToStop = outputWriter;
                        outputWriter = createSensorOutputWriter(context, intent);
                        writerToStart = outputWriter;
                        if (activeService != null && !activeService.destroyed) {
                            writerToStart.ownerService = activeService;
                            activeService.activeWriters++;
                        }
                    }
                }
                if (writerToStop != null) {
                    writerToStop.interrupt();
                }
                if (writerToStart != null) {
                    try {
                        writerToStart.start();
                    } catch (RuntimeException | Error e) {
                        onWriterFinished(writerToStart);
                        throw e;
                    }
                }
                return result;
            }
        };

        /**
         * Gets a string array of all user requested sensor names to listen to
         */
        protected static String[] getUserRequestedSensors(Intent intent) {
            String sensorListString = intent.getStringExtra("sensors");
            if (sensorListString == null) {
                return new String[0];
            }
            List<String> names = new ArrayList<>();
            for (String token : sensorListString.split(",")) {
                String name = token.trim();
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
            return names.toArray(new String[0]);
        }

        /**
         * Gets a list of all sensors to listen to, that were requested and are available
         */
        protected static List<Sensor> getSensorsToListenTo(SensorManager sensorManager, String[] requestedSensors, Intent intent) {
            List<Sensor> availableSensors = new ArrayList<>(sensorManager.getSensorList(Sensor.TYPE_ALL));
            Collections.sort(availableSensors, (s1, s2) -> s1.getName().compareTo(s2.getName()));
            List<Sensor> sensorsToListenTo = new ArrayList<>();

            boolean listenToAll = intent.getBooleanExtra("all", false);

            if (listenToAll) {
                for (Sensor sensor : availableSensors) {
                    if (sensorManager.registerListener(sensorEventListener, sensor, SensorManager.SENSOR_DELAY_UI)) {
                        sensorsToListenTo.add(sensor);
                    }
                }
                Logger.logInfo(LOG_TAG, "Listening to ALL sensors");
            } else {

                // try to find matching sensors that were sent in request
                for (String requestedSensor : requestedSensors) {
                    if (requestedSensor.isEmpty()) {
                        continue;
                    }
                    requestedSensor = requestedSensor.toUpperCase(Locale.ROOT);

                    Sensor shortestMatchSensor = null;
                    int shortestMatchSensorLength = Integer.MAX_VALUE;

                    for (Sensor availableSensor : availableSensors) {
                        String sensorName = availableSensor.getName().toUpperCase(Locale.ROOT);
                        if (sensorName.contains(requestedSensor) && sensorName.length() < shortestMatchSensorLength) {
                            shortestMatchSensor = availableSensor;
                            shortestMatchSensorLength = sensorName.length();
                        }
                    }

                    if (shortestMatchSensor != null && sensorManager.registerListener(
                            sensorEventListener, shortestMatchSensor, SensorManager.SENSOR_DELAY_UI)) {
                        sensorsToListenTo.add(shortestMatchSensor);
                    }
                }
            }
            return sensorsToListenTo;
        }

        /**
         * Clears out sensorEventListener as well as our sensorReadout JSON object
         */
        protected static void clearSensorValues() {
            // prevent duplicate listeners
            if (sensorManager != null) {
                sensorManager.unregisterListener(sensorEventListener);
            }

            // clear out old values
            boolean acquired = false;
            try {
                if (semaphore != null) {
                    semaphore.acquire();
                    acquired = true;
                }
                sensorReadout = new JSONObject();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (acquired) {
                    semaphore.release();
                }
            }
        }


        static BiFunction<Context, String, SensorOutputWriter> writerFactory = SensorOutputWriter::new;

        /**
         * Creates SensorOutputWriter to write sensor values to stdout
         */
        protected static SensorOutputWriter createSensorOutputWriter(Context context, Intent intent) {
            String socketAddress = intent.getStringExtra("socket_output");

            SensorOutputWriter writer = writerFactory.apply(context, socketAddress);
            writer.setOnFinishListener(SensorReaderService::onWriterFinished);

            int delay = intent.getIntExtra("delay", SensorOutputWriter.DEFAULT_DELAY);
            Logger.logInfo(LOG_TAG, "Delay set to: " + delay);
            writer.setDelay(delay);

            int limit = intent.getIntExtra("limit", SensorOutputWriter.DEFAULT_LIMIT);
            Logger.logInfo(LOG_TAG, "SensorOutput limit set to: " + limit);
            writer.setLimit(limit);

            return writer;
        }


        /**
         * Handles continuously writing Sensor info to an OutputStream asynchronously
         */
        static class SensorOutputWriter extends Thread {
            // delay in milliseconds before posting new sensor reading
            static final int MIN_DELAY_MS = 1;
            static final int DEFAULT_DELAY = 1000;

            static final int DEFAULT_LIMIT = Integer.MAX_VALUE;

            interface ActiveOutput {
                void shutdownOutput() throws IOException;
                void shutdownInput() throws IOException;
                void close() throws IOException;
            }

            protected String outputSocketAddress;
            private final LocalSocketAddress resolvedSocketAddress;
            private final RuntimeException socketAddressError;
            protected volatile boolean isRunning;
            private final AtomicBoolean stopped = new AtomicBoolean(false);
            private final AtomicReference<ActiveOutput> activeOutput = new AtomicReference<>();
            protected int delay;
            protected int counter;
            protected int limit = DEFAULT_LIMIT;
            private WriterFinishListener finishListener;
            SensorReaderService ownerService;


            public SensorOutputWriter(Context context, String outputSocketAddress, int delay) {
                this.outputSocketAddress = outputSocketAddress;
                this.delay = normalizeDelay(delay);
                LocalSocketAddress addr = null;
                RuntimeException addrErr = null;
                if (context != null && outputSocketAddress != null) {
                    try {
                        addr = ResultReturner.getApiLocalSocketAddress(context, "output", outputSocketAddress);
                    } catch (RuntimeException e) {
                        addrErr = e;
                    }
                }
                this.resolvedSocketAddress = addr;
                this.socketAddressError = addrErr;
            }

            public SensorOutputWriter(Context context, String outputSocketAddress) {
                this(context, outputSocketAddress, DEFAULT_DELAY);
            }

            static int normalizeDelay(int delay) {
                return Math.max(MIN_DELAY_MS, delay);
            }

            public boolean isRunning() {
                return isRunning;
            }

            void setOnFinishListener(WriterFinishListener finishListener) {
                this.finishListener = finishListener;
            }

            public void setDelay(int delay) {
                this.delay = normalizeDelay(delay);
            }

            public void setLimit(int limit) {
                this.limit = limit;
            }

            protected static String snapshotSensorReadout() throws InterruptedException, JSONException {
                boolean acquired = false;
                try {
                    semaphore.acquire();
                    acquired = true;
                    return sensorReadout.toString(INDENTATION) + "\n";
                } finally {
                    if (acquired) {
                        semaphore.release();
                    }
                }
            }

            protected void writeLoop(PrintWriter writer) throws JSONException {
                while (isRunning && !stopped.get() && !isInterrupted()) {
                    try {
                        Thread.sleep(this.delay);
                    } catch (InterruptedException e) {
                        Logger.logInfo(LOG_TAG, "SensorOutputWriter interrupted: " + e.getMessage());
                        break;
                    }
                    if (!isRunning || stopped.get() || isInterrupted()) {
                        break;
                    }

                    final String payload;
                    try {
                        payload = snapshotSensorReadout();
                    } catch (InterruptedException e) {
                        Logger.logInfo(LOG_TAG, "SensorOutputWriter interrupted while snapshotting: " + e.getMessage());
                        break;
                    }

                    writer.write(payload);
                    writer.flush();
                    if (writer.checkError()) {
                        Logger.logInfo(LOG_TAG, "SensorOutputWriter client disconnected");
                        break;
                    }

                    if (++counter >= limit) {
                        Logger.logInfo(LOG_TAG, "SensorOutput limit reached! Performing cleanup");
                        break;
                    }
                }
                Logger.logInfo(LOG_TAG, "SensorOutputWriter finished");
            }

            protected void attachActiveOutput(ActiveOutput output) {
                activeOutput.set(output);
                if (stopped.get() || isInterrupted()) {
                    closeActiveOutput();
                }
            }

            protected void closeActiveOutput() {
                ActiveOutput output = activeOutput.getAndSet(null);
                if (output != null) {
                    try {
                        output.shutdownOutput();
                    } catch (IOException e) {
                        Logger.logDebug(LOG_TAG, "Shutting down active sensor output: " + e.getMessage());
                    }
                    try {
                        output.shutdownInput();
                    } catch (IOException e) {
                        Logger.logDebug(LOG_TAG, "Shutting down active sensor input: " + e.getMessage());
                    }
                    try {
                        output.close();
                    } catch (IOException e) {
                        Logger.logDebug(LOG_TAG, "Closing active sensor output: " + e.getMessage());
                    }
                }
            }

            protected void runSession() throws IOException, JSONException {
                LocalSocket outputSocket = new LocalSocket();
                try {
                    // Even if cancelled before connect(), connect once and close immediately so
                    // termux-api CLI accept() receives clean EOF instead of blocking forever.
                    if (this.socketAddressError != null) {
                        throw this.socketAddressError;
                    }
                    if (this.resolvedSocketAddress == null) {
                        throw new IOException("Missing output socket address");
                    }
                    outputSocket.connect(this.resolvedSocketAddress);
                    if (stopped.get() || isInterrupted()) {
                        return;
                    }
                    attachActiveOutput(new ActiveOutput() {
                        @Override
                        public void shutdownOutput() throws IOException {
                            outputSocket.shutdownOutput();
                        }

                        @Override
                        public void shutdownInput() throws IOException {
                            outputSocket.shutdownInput();
                        }

                        @Override
                        public void close() throws IOException {
                            outputSocket.close();
                        }
                    });
                    if (stopped.get() || isInterrupted()) {
                        return;
                    }

                    try (PrintWriter writer = new PrintWriter(outputSocket.getOutputStream())) {
                        writeLoop(writer);
                    }
                } finally {
                    closeActiveOutput();
                    try {
                        outputSocket.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            @Override
            public void run() {
                counter = 0;
                isRunning = !stopped.get() && !isInterrupted();

                try {
                    runSession();
                } catch (Exception e) {
                    if (!stopped.get()) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "SensorOutputWriter error", e);
                    }
                } finally {
                    isRunning = false;
                    closeActiveOutput();
                    if (finishListener != null) {
                        finishListener.onFinished(this);
                    }
                }
            }

            @Override
            public void interrupt() {
                this.stopped.set(true);
                this.isRunning = false;
                closeActiveOutput();
                super.interrupt();
            }
        }
    }

    interface WriterFinishListener {
        void onFinished(SensorReaderService.SensorOutputWriter writer);
    }

    /**
     * Interface for handling sensor commands
     */
    interface SensorCommandHandler {
        SensorCommandResult handle(SensorManager sensorManager, final Context context, final Intent intent);
    }

    /**
     * Simple POJO to store result of executing a sensor command
     */
    static class SensorCommandResult {
        public String message = "";
        public ResultType type = ResultType.SINGLE;
        public String error;
    }

    enum ResultType {
        SINGLE,
        CONTINUOUS
    }

}
