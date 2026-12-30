package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.os.Bundle;
import android.util.JsonWriter;

import com.termux.api.util.ResultReturner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBasicTagTechnology;
import org.robolectric.shadows.ShadowNfcAdapter;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    NfcApiTest.CommandIO.class, NfcApiTest.TagIO.class, NfcApiTest.NfcHardware.class
})
public class NfcApiTest {
    // Foreground dispatch still delivers ACTION_TAG_DISCOVERED for unformatted tags.
    @SuppressWarnings("deprecation")
    private static final String ACTION_TAG_DISCOVERED = NfcAdapter.ACTION_TAG_DISCOVERED;

    private final Application app = RuntimeEnvironment.getApplication();

    @After public void reset() {
        CommandIO.sockets.clear();
        CommandIO.outputs.clear();
        TagIO.events.clear();
        TagIO.writeFails = false;
        TagIO.written = null;
        NfcHardware.adapter = null;
    }

    @Test public void foregroundDispatchTargetsSingleTopAndHandlesAllDiscoveryActions() throws Exception {
        ActivityInfo activityInfo = app.getPackageManager().getActivityInfo(
            new ComponentName(app, NfcAPI.NfcActivity.class), 0);
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, activityInfo.launchMode);
        ShadowNfcAdapter adapter = enableNfc();
        for (String action : List.of(ACTION_TAG_DISCOVERED,
                NfcAdapter.ACTION_NDEF_DISCOVERED, NfcAdapter.ACTION_TECH_DISCOVERED)) {
            try (var activity = activity(readRequest(action))) {
                var pending = shadowOf(adapter.getIntent());
                assertEquals(Intent.FLAG_ACTIVITY_SINGLE_TOP, pending.getSavedIntent().getFlags());
                assertEquals(android.app.PendingIntent.FLAG_MUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                    pending.getFlags());
                assertNull(adapter.getFilters());
                assertNull(adapter.getTechLists());
                activity.newIntent(discovery(action, NdefRecord.createTextRecord("en", "Fold")));
                assertEquals(action, CommandIO.sockets.getLast());
                assertEquals("Fold", new JSONObject(CommandIO.outputs.getLast())
                    .getJSONObject("Record").getString("Payload"));
                assertTrue(activity.get().isFinishing());
            }
        }
    }

    @Test public void pauseWithoutForegroundDispatchDoesNotDisableOrReportTwice() {
        ShadowNfcAdapter adapter = enableNfc();
        adapter.setEnabled(false);
        try (var activity = activity(readRequest("disabled"))) {
            activity.pause();
            assertNull(adapter.getEnabledActivity());
            assertNull(adapter.getDisabledActivity());
            assertEquals(List.of("disabled"), CommandIO.sockets);
        }
        NfcHardware.adapter = null;
        try (var activity = activity(readRequest("missing"))) {
            activity.pause();
            assertEquals(List.of("disabled", "missing"), CommandIO.sockets);
        }
    }

    @Test public void overlappingActivitiesKeepTheirOwnCliSockets() {
        enableNfc();
        try (var first = activity(readRequest("first")); var second = activity(readRequest("second"))) {
            second.newIntent(discovery(ACTION_TAG_DISCOVERED, NdefRecord.createTextRecord("en", "2")));
            first.newIntent(discovery(ACTION_TAG_DISCOVERED, NdefRecord.createTextRecord("en", "1")));
            assertEquals(List.of("second", "first"), CommandIO.sockets);
        }
    }

    @Test public void newTopRequestSurvivesRecreationAndDoesNotReusePriorSockets() throws Exception {
        enableNfc();
        try (var activity = activity(readRequest("previous"))) {
            activity.newIntent(readRequest("replacement"));
            activity.recreate();
            activity.newIntent(discovery(ACTION_TAG_DISCOVERED, NdefRecord.createTextRecord("en", "replacement")));
            assertEquals(List.of("previous", "replacement"), CommandIO.sockets);
            assertEquals("Canceled", new JSONObject(CommandIO.outputs.getFirst()).getString("error"));
            assertEquals("replacement", new JSONObject(CommandIO.outputs.getLast()).getJSONObject("Record").getString("Payload"));
        }
    }

    @Test public void finishingWithoutTagCompletesThePendingRequestOnce() throws Exception {
        enableNfc();
        try (var activity = activity(readRequest("back"))) {
            activity.get().finish();
        }

        assertEquals(List.of("back"), CommandIO.sockets);
        assertEquals("Canceled", new JSONObject(CommandIO.outputs.getFirst()).getString("error"));
    }

    @Test public void readDecodesUtf16AndPreservesEmptyAndNonTextPayloads() throws Exception {
        byte[] text = "Fold 🌈".getBytes(StandardCharsets.UTF_16);
        byte[] payload = new byte[text.length + 3];
        payload[0] = (byte) 0x82;
        payload[1] = 'e';
        payload[2] = 'n';
        System.arraycopy(text, 0, payload, 3, text.length);
        var utf16 = new NdefRecord(NdefRecord.TNF_WELL_KNOWN, NdefRecord.RTD_TEXT, null, payload);
        var other = new NdefRecord(NdefRecord.TNF_WELL_KNOWN, new byte[]{'x'}, null, new byte[]{'O', 'K'});
        var empty = new NdefRecord(NdefRecord.TNF_EMPTY, null, null, null);
        StringWriter output = new StringWriter();
        new NfcAPI.NfcActivity().readNDEFTag(discovery(ACTION_TAG_DISCOVERED, utf16, other, empty),
            new JsonWriter(output));
        var records = new JSONObject(output.toString()).getJSONArray("Record");
        assertEquals("Fold 🌈", records.getJSONObject(0).getString("Payload"));
        assertEquals("OK", records.getJSONObject(1).getString("Payload"));
        assertEquals("", records.getJSONObject(2).getString("Payload"));
    }

    @Test public void fullReadReportsUriOfEachRecordIndependently() throws Exception {
        var text = NdefRecord.createTextRecord("en", "Example");
        var uri = NdefRecord.createUri("https://example.org/page");
        for (var records : List.of(new NdefRecord[]{uri, text}, new NdefRecord[]{text, uri})) {
            StringWriter output = new StringWriter();
            new NfcAPI.NfcActivity().readFullNDEFTag(discovery(NfcAdapter.ACTION_NDEF_DISCOVERED, records),
                new JsonWriter(output));
            var result = new JSONObject(output.toString()).getJSONArray("record");
            int uriIndex = records[0] == uri ? 0 : 1;
            assertEquals("https://example.org/page", result.getJSONObject(uriIndex).getString("URI"));
            assertFalse(result.getJSONObject(1 - uriIndex).has("URI"));
        }
    }

    @Test public void malformedTextAndMissingNdefProduceCompleteErrorObjects() throws Exception {
        enableNfc();
        var malformed = new NdefRecord(NdefRecord.TNF_WELL_KNOWN, NdefRecord.RTD_TEXT, null, new byte[]{8, 'e'});
        for (Intent tag : List.of(discovery(ACTION_TAG_DISCOVERED, malformed),
                new Intent(ACTION_TAG_DISCOVERED),
                new Intent(ACTION_TAG_DISCOVERED).putExtra(NfcAdapter.EXTRA_TAG, tag(null)),
                new Intent(ACTION_TAG_DISCOVERED).putExtra(NfcAdapter.EXTRA_TAG,
                    ShadowNfcAdapter.createMockTag()))) {
            try (var activity = activity(readRequest("invalid"))) {
                activity.newIntent(tag);
                assertTrue(new JSONObject(CommandIO.outputs.getLast()).has("error"));
            }
        }
    }

    @Test public void writeValidatesBeforeConnectingAndClosesWhenWriteFails() throws Exception {
        enableNfc();
        Intent write = readRequest("writer").putExtra("mode", "write").putExtra("param", "text");
        for (Intent request : List.of(write, new Intent(write).putExtra("value", "a"),
                new Intent(write).putExtra("value", "b"), new Intent(write).putExtra("value", "c"))) {
            var records = NdefRecord.createTextRecord("en", "tag");
            Intent scanned = discovery(ACTION_TAG_DISCOVERED, records);
            String value = request.getStringExtra("value");
            if ("a".equals(value)) scanned.removeExtra(NfcAdapter.EXTRA_TAG);
            if ("b".equals(value)) scanned.putExtra(NfcAdapter.EXTRA_TAG, tag(null, false, 128));
            if ("c".equals(value)) scanned.putExtra(NfcAdapter.EXTRA_TAG, tag(null, true, 2));
            try (var activity = activity(request)) {
                activity.newIntent(scanned);
                assertTrue(new JSONObject(CommandIO.outputs.getLast()).has("error"));
                assertTrue(TagIO.events.isEmpty());
            }
        }
        TagIO.writeFails = true;
        try (var activity = activity(new Intent(write).putExtra("value", "accepted"))) {
            activity.newIntent(discovery(ACTION_TAG_DISCOVERED, NdefRecord.createTextRecord("en", "tag")));
            assertEquals(List.of("connect", "write", "close"), TagIO.events);
            assertTrue(new JSONObject(CommandIO.outputs.getLast()).has("error"));
        }
    }

    @Test public void successfulNdefWriteReturnsJsonAfterClosingTag() throws Exception {
        enableNfc();
        Intent request = readRequest("writer").putExtra("mode", "write")
            .putExtra("param", "text").putExtra("value", "Fold");
        try (var activity = activity(request)) {
            activity.newIntent(discovery(ACTION_TAG_DISCOVERED, NdefRecord.createTextRecord("en", "old")));
        }

        assertEquals(List.of("connect", "write", "close"), TagIO.events);
        assertArrayEquals(new NdefRecord[]{NdefRecord.createTextRecord("en", "Fold")}, TagIO.written.getRecords());
        assertEquals(List.of("writer"), CommandIO.sockets);
        assertEquals("ok", new JSONObject(CommandIO.outputs.getFirst()).getString("status"));
    }

    @Test public void invalidRequestsFinishImmediatelyWithoutForegroundDispatch() throws Exception {
        ShadowNfcAdapter adapter = enableNfc();
        List<Intent> invalidRequests = List.of(
            new Intent().putExtra("socket_output", "bad-mode").putExtra("mode", "erase"),
            new Intent().putExtra("socket_output", "bad-read-param").putExtra("mode", "read").putExtra("param", "bogus"),
            new Intent().putExtra("socket_output", "bad-write-param").putExtra("mode", "write").putExtra("param", "uri"),
            new Intent().putExtra("socket_output", "missing-value").putExtra("mode", "write").putExtra("param", "text")
        );
        List<String[]> expectedErrors = List.of(
            new String[]{"bad-mode", "Wrong Params", "Should be correct mode value"},
            new String[]{"bad-read-param", "Wrong Params", "Should be correct param value"},
            new String[]{"bad-write-param", "Wrong Params", "Should be text for TAG"},
            new String[]{"missing-value", "exception", "Missing NFC text value"}
        );

        for (int i = 0; i < invalidRequests.size(); i++) {
            try (var activity = activity(invalidRequests.get(i))) {
                assertTrue(activity.get().isFinishing());
                assertNull(adapter.getEnabledActivity());
                assertEquals(expectedErrors.get(i)[0], CommandIO.sockets.getLast());
                JSONObject json = new JSONObject(CommandIO.outputs.getLast());
                assertEquals(expectedErrors.get(i)[1], json.getString("error"));
                assertEquals(expectedErrors.get(i)[2], json.getString("description"));
            }
        }
    }

    @Test public void invalidSingleTopNewIntentCancelsPreviousAndFinishesWithoutReenablingDispatch() throws Exception {
        ShadowNfcAdapter adapter = enableNfc();
        List<Intent> invalidRequests = List.of(
            new Intent().putExtra("socket_output", "new-bad-mode").putExtra("mode", "unknown"),
            new Intent().putExtra("socket_output", "new-bad-read").putExtra("mode", "read").putExtra("param", "invalid"),
            new Intent().putExtra("socket_output", "new-bad-write").putExtra("mode", "write").putExtra("param", "other"),
            new Intent().putExtra("socket_output", "new-missing-value").putExtra("mode", "write").putExtra("param", "text")
        );

        for (Intent invalid : invalidRequests) {
            CommandIO.sockets.clear();
            CommandIO.outputs.clear();
            try (var activity = activity(readRequest("active-read"))) {
                assertSame(activity.get(), adapter.getEnabledActivity());
                activity.pause();
                assertSame(activity.get(), adapter.getDisabledActivity());
                adapter.setEnabled(true);
                activity.newIntent(invalid);
                assertTrue(activity.get().isFinishing());
                assertEquals(List.of("active-read", invalid.getStringExtra("socket_output")), CommandIO.sockets);
                assertEquals("Canceled", new JSONObject(CommandIO.outputs.getFirst()).getString("error"));
                assertTrue(new JSONObject(CommandIO.outputs.getLast()).has("error"));

                // Resuming a finishing activity must not re-enable foreground dispatch.
                NfcHardware.adapter = Shadow.newInstanceOf(NfcAdapter.class);
                ShadowNfcAdapter freshAdapter = shadowOf(NfcHardware.adapter);
                freshAdapter.setEnabled(true);
                activity.resume();
                assertNull(freshAdapter.getEnabledActivity());
                adapter = freshAdapter;
            }
        }
    }

    @Test public void receiverWithoutExtrasStillLaunchesStatusActivity() {
        NfcAPI.onReceive(app, new Intent());
        assertEquals(NfcAPI.NfcActivity.class.getName(), shadowOf(app).getNextStartedActivity().getComponent().getClassName());
    }

    private ShadowNfcAdapter enableNfc() {
        NfcHardware.adapter = Shadow.newInstanceOf(NfcAdapter.class);
        ShadowNfcAdapter adapter = shadowOf(NfcHardware.adapter);
        adapter.setEnabled(true);
        return adapter;
    }

    private static ActivityController<NfcAPI.NfcActivity> activity(Intent intent) {
        return Robolectric.buildActivity(NfcAPI.NfcActivity.class, intent).setup();
    }

    private static Intent readRequest(String socket) {
        return new Intent().putExtra("mode", "read").putExtra("socket_output", socket);
    }

    private static Intent discovery(String action, NdefRecord... records) {
        NdefMessage message = new NdefMessage(records);
        return new Intent(action).putExtra(NfcAdapter.EXTRA_TAG, tag(message))
            .putExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, new NdefMessage[]{message});
    }

    private static Tag tag(NdefMessage message) {
        return tag(message, true, 128);
    }

    private static Tag tag(NdefMessage message, boolean writable, int maxSize) {
        Bundle extras = new Bundle();
        extras.putParcelable("ndefmsg", message);
        extras.putInt("ndefmaxlength", maxSize);
        extras.putInt("ndefcardstate", writable ? 2 : 1);
        extras.putInt("ndeftype", 2);
        return ReflectionHelpers.callStaticMethod(Tag.class, "createMockTag",
            ClassParameter.from(byte[].class, new byte[]{1}), ClassParameter.from(int[].class, new int[]{6}),
            ClassParameter.from(Bundle[].class, new Bundle[]{extras}), ClassParameter.from(long.class, 0L));
    }

    @Implements(NfcAdapter.class)
    public static class NfcHardware extends ShadowNfcAdapter {
        static NfcAdapter adapter;

        @Implementation protected static NfcAdapter getDefaultAdapter(Context context) { return adapter; }
    }

    @Implements(Ndef.class)
    public static class TagIO extends ShadowBasicTagTechnology {
        static final List<String> events = new ArrayList<>();
        static boolean writeFails;
        static NdefMessage written;

        @Override @Implementation protected void connect() { events.add("connect"); }
        @Implementation protected void writeNdefMessage(NdefMessage message) throws IOException {
            events.add("write");
            if (writeFails) throw new IOException("Tag removed while writing");
            written = message;
        }
        @Override @Implementation protected void close() { events.add("close"); }
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CommandIO {
        static final List<String> sockets = new ArrayList<>();
        static final List<String> outputs = new ArrayList<>();

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            StringWriter output = new StringWriter();
            writer.writeResult(new PrintWriter(output));
            sockets.add(intent.getStringExtra("socket_output"));
            outputs.add(output.toString());
            if (onFinished != null) onFinished.run();
        }
    }
}
