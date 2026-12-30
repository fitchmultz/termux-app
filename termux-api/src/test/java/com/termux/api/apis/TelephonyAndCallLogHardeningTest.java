package com.termux.api.apis;

import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Color;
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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.CellInfoGsmBuilder;
import org.robolectric.shadows.CellInfoLteBuilder;
import org.robolectric.shadows.CellInfoNrBuilder;
import org.robolectric.shadows.CellInfoWcdmaBuilder;
import org.robolectric.shadows.CellSignalStrengthGsmBuilder;
import org.robolectric.shadows.CellSignalStrengthLteBuilder;
import org.robolectric.shadows.CellSignalStrengthNrBuilder;
import org.robolectric.shadows.CellSignalStrengthWcdmaBuilder;
import org.robolectric.shadows.ShadowTelephonyManager;
import org.robolectric.shadows.ShadowToast;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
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
        protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            lastContext = receiver != null ? receiver : context;
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter();
            if (writer != null) {
                writer.writeResult(new PrintWriter(output));
            }
            stdout = output.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    @Implements(TelephonyManager.class)
    public static class ConfigurableTelephonyShadow extends ShadowTelephonyManager {
        static Supplier<List<CellInfo>> cellInfoSupplier = Collections::emptyList;
        static boolean denyDeviceInfo;

        @Implementation
        @Override
        protected List<CellInfo> getAllCellInfo() {
            return cellInfoSupplier.get();
        }

        @Implementation
        @Override
        protected String getDeviceSoftwareVersion() {
            if (denyDeviceInfo) throw new SecurityException("READ_PHONE_STATE required");
            return super.getDeviceSoftwareVersion();
        }
    }

    public static class FakeCallLogProvider extends ContentProvider {
        static Supplier<Cursor> cursorSupplier = () -> null;
        static Uri lastQuery;

        @Override
        public boolean onCreate() {
            return true;
        }

        @Nullable
        @Override
        public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                @Nullable String[] selectionArgs, @Nullable String sortOrder) {
            lastQuery = uri;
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
        ConfigurableTelephonyShadow.denyDeviceInfo = false;
        FakeCallLogProvider.cursorSupplier = () -> null;
        FakeCallLogProvider.lastQuery = null;
        Robolectric.buildContentProvider(FakeCallLogProvider.class).create(CallLog.AUTHORITY);
    }

    @After
    public void tearDown() {
        CapturingCommandIO.reset();
        ConfigurableTelephonyShadow.cellInfoSupplier = Collections::emptyList;
        ConfigurableTelephonyShadow.denyDeviceInfo = false;
        FakeCallLogProvider.cursorSupplier = () -> null;
        FakeCallLogProvider.lastQuery = null;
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

    @Test
    public void sparseCallLogUsesSafePaginationAndRootLocale() throws Exception {
        MatrixCursor rows = new MatrixCursor(new String[]{CallLog.Calls.DATE, CallLog.Calls.DURATION});
        rows.addRow(new Object[]{1_700_000_001_000L, 3661});
        rows.addRow(new Object[]{1_700_000_000_000L, 62});
        FakeCallLogProvider.cursorSupplier = () -> rows;
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            CallLogAPI.onReceive(app, new Intent().putExtra("offset", -2).putExtra("limit", -3));
        } finally {
            Locale.setDefault(previous);
        }

        assertEquals("0", FakeCallLogProvider.lastQuery.getQueryParameter(CallLog.Calls.OFFSET_PARAM_KEY));
        assertEquals("50", FakeCallLogProvider.lastQuery.getQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY));
        JSONArray output = new JSONArray(CapturingCommandIO.stdout);
        assertEquals(2, output.length());
        assertEquals("01:02", output.getJSONObject(0).getString("duration"));
        assertEquals("01:01:01", output.getJSONObject(1).getString("duration"));
        assertFalse(output.getJSONObject(0).has("sim_id"));
        assertTrue(output.getJSONObject(0).getString("date").matches("2023-[0-9]{2}-[0-9]{2} [0-9:]{8}"));
        assertTrue(rows.isClosed());
    }

    @Test
    public void callLogDoesNotReadRowsWhenCursorCannotMoveToLast() throws Exception {
        MatrixCursor rows = new MatrixCursor(new String[]{CallLog.Calls.NUMBER}) {
            @Override public boolean onMove(int oldPosition, int newPosition) { return false; }
        };
        rows.addRow(new Object[]{"+15551234"});
        FakeCallLogProvider.cursorSupplier = () -> rows;

        CallLogAPI.onReceive(app, new Intent());

        assertEquals(0, new JSONArray(CapturingCommandIO.stdout).length());
        assertTrue(rows.isClosed());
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

    // Verifies legacy CellInfoCdma decoding omits unavailable fields without throwing.
    @SuppressWarnings("deprecation")
    @Test
    public void cellInfoOmitsUnavailableMeasurementsButKeepsKnownSignals() throws Exception {
        ConfigurableTelephonyShadow.cellInfoSupplier = () -> List.of(
            CellInfoLteBuilder.newBuilder().setCellSignalStrength(CellSignalStrengthLteBuilder.newBuilder()
                .setRsrp(CellInfo.UNAVAILABLE).build()).build(),
            CellInfoNrBuilder.newBuilder().setCellSignalStrength(CellSignalStrengthNrBuilder.newBuilder()
                .setSsRsrp(CellInfo.UNAVAILABLE).build()).build(),
            CellInfoGsmBuilder.newBuilder().setCellSignalStrength(CellSignalStrengthGsmBuilder.newBuilder()
                .setRssi(CellInfo.UNAVAILABLE).build()).build(),
            CellInfoWcdmaBuilder.newBuilder().setCellSignalStrength(CellSignalStrengthWcdmaBuilder.newBuilder()
                .setRssi(CellInfo.UNAVAILABLE).setRscp(CellInfo.UNAVAILABLE).build()).build(),
            Shadow.newInstanceOf(android.telephony.CellInfoCdma.class),
            CellInfoLteBuilder.newBuilder().setCellSignalStrength(CellSignalStrengthLteBuilder.newBuilder()
                .setRsrp(-100).build()).build());

        TelephonyAPI.onReceiveTelephonyCellInfo(new TermuxApiReceiver(), app, new Intent());

        JSONArray records = new JSONArray(CapturingCommandIO.stdout);
        for (int i = 0; i < 5; i++) {
            JSONObject cell = records.getJSONObject(i);
            assertFalse(cell.getString("type"), cell.has("asu"));
            assertFalse(cell.getString("type"), cell.has("dbm"));
        }
        JSONObject cdma = records.getJSONObject(4);
        for (String name : List.of("cdma_dbm", "cdma_ecio", "evdo_dbm", "evdo_ecio", "evdo_snr",
                "basestation", "latitude", "longitude", "network", "system")) {
            assertFalse(name, cdma.has(name));
        }
        assertEquals(-100, records.getJSONObject(5).getInt("dbm"));
        assertEquals(40, records.getJSONObject(5).getInt("asu"));
    }

    @Test
    public void deviceInfoReturnsOneErrorObjectForMissingServiceOrPermission() throws Exception {
        Context noTelephony = new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                return Context.TELEPHONY_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
        var receiver = new TermuxApiReceiver();
        TelephonyAPI.onReceiveTelephonyDeviceInfo(receiver, noTelephony, new Intent());
        assertEquals("TelephonyManager not available", new JSONObject(CapturingCommandIO.stdout).getString("API_ERROR"));

        ConfigurableTelephonyShadow.denyDeviceInfo = true;
        TelephonyAPI.onReceiveTelephonyDeviceInfo(receiver, app, new Intent());
        JSONObject error = new JSONObject(CapturingCommandIO.stdout);
        assertEquals(1, error.length());
        assertTrue(error.getString("API_ERROR").contains("READ_PHONE_STATE required"));
    }

    @Test
    public void phoneCallEncodesDialStringAndCompletesWhenNoActivityCanHandleIt() {
        String number = "*123#+%23";
        var receiver = new TermuxApiReceiver();
        Context missingDialer = new ContextWrapper(app) {
            @Override public void startActivity(Intent intent) {
                assertEquals(Intent.ACTION_CALL, intent.getAction());
                assertEquals("tel", intent.getData().getScheme());
                assertEquals(number, intent.getData().getSchemeSpecificPart());
                assertNull(intent.getData().getFragment());
                throw new ActivityNotFoundException();
            }
        };

        TelephonyAPI.onReceiveTelephonyCall(receiver, missingDialer, new Intent().putExtra("number", number));

        assertSame(receiver, CapturingCommandIO.lastContext);
    }

    @Test
    public void toastFromThreadWithoutLooperFallsBackForMalformedColors() throws Exception {
        CapturingCommandIO.stdin = "Worker toast";
        Intent intent = new Intent().putExtra("background", 12).putExtra("text_color", (String) null);
        assertEquals(Color.GRAY, ToastAPI.getColorExtra(intent, "background", Color.GRAY));
        assertEquals(Color.WHITE, ToastAPI.getColorExtra(intent, "text_color", Color.WHITE));
        var post = new FutureTask<>(() -> ToastAPI.onReceive(app, intent), null);
        new Thread(post).start();
        post.get(2, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Worker toast", ShadowToast.getTextOfLatestToast());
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
