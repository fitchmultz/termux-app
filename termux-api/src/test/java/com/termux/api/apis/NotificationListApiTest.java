package com.termux.api.apis;

import android.app.Application;
import android.app.Notification;
import android.service.notification.StatusBarNotification;
import android.util.JsonWriter;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.StringWriter;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static android.os.Process.myUserHandle;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class NotificationListApiTest {

    private Application app;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        disconnectActiveListener();
    }

    @After
    public void tearDown() {
        disconnectActiveListener();
    }

    private static void disconnectActiveListener() {
        var listener = NotificationListAPI.NotificationService.get();
        if (listener != null) {
            listener.onListenerDisconnected();
        }
    }

    @Test
    public void returnsCleanApiErrorObjectWithoutFallingThroughToBeginArray() throws Exception {
        new NotificationListAPI.NotificationService() {
            @Override
            public StatusBarNotification[] getActiveNotifications() {
                throw new SecurityException("missing notification listener permission");
            }
        }.onListenerConnected();

        StringWriter sw = new StringWriter();
        JsonWriter writer = new JsonWriter(sw);
        NotificationListAPI.listNotifications(app, writer);
        writer.flush();

        JSONObject parsed = new JSONObject(sw.toString());
        assertTrue(parsed.has("API_ERROR"));
        assertTrue(parsed.getString("API_ERROR").contains("missing notification listener permission"));
    }

    // StatusBarNotification has no non-deprecated public constructor for unit tests.
    @SuppressWarnings("deprecation")
    @Test
    public void survivesAbsentExtrasAndNullLineEntries() throws Exception {
        Notification bare = new Notification();
        bare.extras = null;
        Notification chat = new Notification();
        chat.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, new CharSequence[]{"first", null, "last"});
        chat.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "Expanded");
        chat.when = 1_700_000_000_000L;
        new NotificationListAPI.NotificationService() {
            @Override
            public StatusBarNotification[] getActiveNotifications() {
                return new StatusBarNotification[]{
                    new StatusBarNotification("chat", "chat", 1, null, 1, 1, 0, bare, myUserHandle(), 1),
                    new StatusBarNotification("chat", "chat", 2, null, 1, 1, 0, chat, myUserHandle(), 2)
                };
            }
        }.onListenerConnected();

        Locale previous = Locale.getDefault();
        StringWriter output = new StringWriter();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            NotificationListAPI.listNotifications(app, new JsonWriter(output));
        } finally {
            Locale.setDefault(previous);
        }

        JSONArray notifications = new JSONArray(output.toString());
        assertEquals(2, notifications.length());
        assertEquals("", notifications.getJSONObject(0).getString("content"));
        JSONObject rendered = notifications.getJSONObject(1);
        assertEquals("Expanded", rendered.getString("content"));
        assertEquals("[\"first\",\"last\"]", rendered.getJSONArray("lines").toString());
        assertTrue(rendered.getString("when").matches("2023-[0-9]{2}-[0-9]{2} [0-9:]{8}"));
    }

    @Test
    public void staleListenerDisconnectCannotClearNewConnection() {
        var previous = new NotificationListAPI.NotificationService();
        var replacement = new NotificationListAPI.NotificationService();
        previous.onListenerConnected();
        replacement.onListenerConnected();
        previous.onListenerDisconnected();
        assertSame(replacement, NotificationListAPI.NotificationService.get());
        replacement.onListenerDisconnected();
        assertNull(NotificationListAPI.NotificationService.get());
    }

    @Test
    public void interruptedListenerWaitPreservesInterruptFlag() throws Exception {
        var wait = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            var error = assertThrows(IllegalStateException.class,
                () -> NotificationListAPI.NotificationService.getNotificationListenerService(app));
            assertTrue(error.getCause() instanceof InterruptedException);
            return Thread.currentThread().isInterrupted();
        });
        Thread worker = new Thread(wait, "NotificationListenerInterruptTest");
        worker.setDaemon(true);
        worker.start();
        try {
            assertTrue(wait.get(2, TimeUnit.SECONDS));
        } finally {
            worker.join(2000);
        }
    }
}
