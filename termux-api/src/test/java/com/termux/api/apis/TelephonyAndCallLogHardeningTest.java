package com.termux.api.apis;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;
import android.provider.CallLog;
import android.telephony.CellInfo;
import android.telephony.TelephonyManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowTelephonyManager;
import org.robolectric.shadows.ShadowToast;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 37,
    application = Application.class,
    shadows = {
        TelephonyAndCallLogHardeningTest.CapturingCommandIO.class,
        TelephonyAndCallLogHardeningTest.ConfigurableTelephonyShadow.class
    }
)
public class TelephonyAndCallLogHardeningTest {

    private final Application app = RuntimeEnvironment.getApplication();

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CapturingCommandIO {
        static Object lastContext;
        static String stdin = "";
        static String stdout;

        static void reset() {
            lastContext = null;
            stdin = "";
            stdout = null;
        }

        @Implementation
        protected static void returnData(Object context, Intent intent,
                ResultReturner.ResultWriter writer) throws Exception {
            lastContext = context;
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter();
            if (writer != null) {
                writer.writeResult(new PrintWriter(output));
            }
            stdout = output.toString();
        }
    }

    @Implements(TelephonyManager.class)
    public static class ConfigurableTelephonyShadow extends ShadowTelephonyManager {
        static Supplier<List<CellInfo>> cellInfoSupplier = Collections::emptyList;

        @Implementation
        @Override
        protected List<CellInfo> getAllCellInfo() {
            return cellInfoSupplier.get();
        }
    }

    public static class FakeCallLogProvider extends ContentProvider {
        static Supplier<Cursor> cursorSupplier = () -> null;

        @Override
        public boolean onCreate() {
            return true;
        }

        @Nullable
        @Override
        public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                @Nullable String[] selectionArgs, @Nullable String sortOrder) {
            return cursorSupplier.get();
        }

        @Nullable @Override public String getType(@NonNull Uri uri) { return null; }
        @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) { return null; }
        @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
        @Override public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
    }

    @Before
    public void setUp() {
        CapturingCommandIO.reset();
        ConfigurableTelephonyShadow.cellInfoSupplier = Collections::emptyList;
        FakeCallLogProvider.cursorSupplier = () -> null;
        Robolectric.buildContentProvider(FakeCallLogProvider.class).create(CallLog.AUTHORITY);
    }

    @After
    public void tearDown() {
        CapturingCommandIO.reset();
        ConfigurableTelephonyShadow.cellInfoSupplier = Collections::emptyList;
        FakeCallLogProvider.cursorSupplier = () -> null;
    }

    // S23-13: CallLogAPI handles null cursor cleanly with empty JSON array
    @Test
    public void callLogHandlesNullCursorByEmittingEmptyJsonArray() throws Exception {
        FakeCallLogProvider.cursorSupplier = () -> null;

        CallLogAPI.onReceive(app, new Intent());

        assertNotNull(CapturingCommandIO.stdout);
        JSONArray arr = new JSONArray(CapturingCommandIO.stdout);
        assertEquals(0, arr.length());
    }

    // S23-16: TelephonyAPI fetches getAllCellInfo() before beginArray() and emits API_ERROR on SecurityException
    @Test
    public void telephonyCellInfoEmitsApiErrorObjectOnSecurityException() throws Exception {
        ConfigurableTelephonyShadow.cellInfoSupplier = () -> {
            throw new SecurityException("ACCESS_FINE_LOCATION required");
        };

        TelephonyAPI.onReceiveTelephonyCellInfo(new TermuxApiReceiver(), app, new Intent());

        assertNotNull(CapturingCommandIO.stdout);
        JSONObject obj = new JSONObject(CapturingCommandIO.stdout);
        assertTrue("Expected API_ERROR object, got: " + CapturingCommandIO.stdout, obj.has("API_ERROR"));
        assertTrue(obj.getString("API_ERROR").contains("ACCESS_FINE_LOCATION required"));
    }

    @Test
    public void telephonyCellInfoReturnsEmptyArrayWhenNoCellsPresent() throws Exception {
        ConfigurableTelephonyShadow.cellInfoSupplier = Collections::emptyList;

        TelephonyAPI.onReceiveTelephonyCellInfo(new TermuxApiReceiver(), app, new Intent());

        assertNotNull(CapturingCommandIO.stdout);
        JSONArray arr = new JSONArray(CapturingCommandIO.stdout);
        assertEquals(0, arr.length());
    }

    // S23-18: ToastAPI and CallLogAPI TermuxApiReceiver overloads pass apiReceiver to ResultReturner.returnData
    @Test
    public void toastApiReceiverOverloadPassesApiReceiverAndLegacyOverloadDelegates() {
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        CapturingCommandIO.stdin = "Receiver toast";
        ToastAPI.onReceive(receiver, app, new Intent());
        shadowOf(Looper.getMainLooper()).idle();

        assertSame("ToastAPI receiver overload must pass apiReceiver to ResultReturner",
            receiver, CapturingCommandIO.lastContext);
        assertEquals("Receiver toast", ShadowToast.getTextOfLatestToast());

        CapturingCommandIO.reset();
        CapturingCommandIO.stdin = "Legacy toast";
        ToastAPI.onReceive(app, new Intent());
        shadowOf(Looper.getMainLooper()).idle();

        assertSame("ToastAPI legacy overload must delegate with context",
            app, CapturingCommandIO.lastContext);
        assertEquals("Legacy toast", ShadowToast.getTextOfLatestToast());
    }

    @Test
    public void callLogApiReceiverOverloadPassesApiReceiverAndLegacyOverloadDelegates() throws Exception {
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        FakeCallLogProvider.cursorSupplier = () -> null;

        CallLogAPI.onReceive(receiver, app, new Intent());

        assertSame("CallLogAPI receiver overload must pass apiReceiver to ResultReturner",
            receiver, CapturingCommandIO.lastContext);
        assertEquals(0, new JSONArray(CapturingCommandIO.stdout).length());

        CapturingCommandIO.reset();
        CallLogAPI.onReceive(app, new Intent());

        assertSame("CallLogAPI legacy overload must delegate with context",
            app, CapturingCommandIO.lastContext);
        assertEquals(0, new JSONArray(CapturingCommandIO.stdout).length());
    }
}
