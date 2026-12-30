package com.termux.api.apis;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow.*;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Runs production ResultReturner against the test socket shared with the transport tests. */
final class HardwareApiResult {
    final Intent intent;
    private final String socket = UUID.randomUUID().toString();
    private final CountDownLatch connected = new CountDownLatch(1);

    HardwareApiResult(Intent intent) {
        this.intent = intent.putExtra("socket_output", socket);
        connectEnteredBySocket.put(socket, connected);
    }

    String await() throws InterruptedException {
        assertTrue("Result socket must connect", connected.await(3, TimeUnit.SECONDS));
        Thread worker = workerThreadBySocket.get(socket);
        worker.join(3000);
        assertFalse("Result transport must finish", worker.isAlive());
        return outputBySocket.get(socket).toString(StandardCharsets.UTF_8);
    }

    static String run(Intent intent, Consumer<Intent> command) throws InterruptedException {
        HardwareApiResult result = new HardwareApiResult(intent);
        command.accept(result.intent);
        return result.await();
    }

    static Context withoutService(Context base, String missing) {
        return new ContextWrapper(base) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public Object getSystemService(String name) {
                return missing.equals(name) ? null : super.getSystemService(name);
            }
        };
    }
}
