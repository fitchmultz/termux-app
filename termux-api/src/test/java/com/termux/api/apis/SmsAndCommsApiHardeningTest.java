package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.BaseColumns;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.Telephony.Sms;
import android.provider.Telephony.TextBasedSmsColumns;
import android.telephony.SubscriptionManager;
import android.telephony.SmsManager;
import android.util.JsonWriter;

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
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 37,
    application = Application.class,
    shadows = SmsAndCommsApiHardeningTest.SyncCommandIO.class
)
public class SmsAndCommsApiHardeningTest {

    private final Application app = RuntimeEnvironment.getApplication();

    record RecordedQuery(Uri uri, String selection, String[] selectionArgs, String sortOrder) {}

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class SyncCommandIO {
        static String stdin = "";
        static String stdout;

        @Implementation
        protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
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

    public static class FakeSmsProvider extends ContentProvider {
        static final List<RecordedQuery> queries = new ArrayList<>();
        static Function<RecordedQuery, Cursor> responder = q -> null;

        static void reset() {
            queries.clear();
            responder = q -> null;
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Nullable
        @Override
        public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                @Nullable String[] selectionArgs, @Nullable String sortOrder) {
            RecordedQuery q = new RecordedQuery(uri, selection, selectionArgs, sortOrder);
            queries.add(q);
            return responder.apply(q);
        }

        @Nullable @Override public String getType(@NonNull Uri uri) { return null; }
        @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) { return null; }
        @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
        @Override public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
    }

    public static class FakeContactsProvider extends ContentProvider {
        static Function<RecordedQuery, Cursor> responder = q -> null;

        static void reset() {
            responder = q -> null;
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Nullable
        @Override
        public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                @Nullable String[] selectionArgs, @Nullable String sortOrder) {
            return responder.apply(new RecordedQuery(uri, selection, selectionArgs, sortOrder));
        }

        @Nullable @Override public String getType(@NonNull Uri uri) { return null; }
        @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) { return null; }
        @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
        @Override public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
    }

    private static MatrixCursor smsRow(int threadId, String address, String body, long date, int id, int type) {
        MatrixCursor c = new MatrixCursor(new String[]{
            TextBasedSmsColumns.THREAD_ID,
            TextBasedSmsColumns.ADDRESS,
            TextBasedSmsColumns.BODY,
            TextBasedSmsColumns.DATE,
            BaseColumns._ID,
            TextBasedSmsColumns.TYPE,
            TextBasedSmsColumns.READ
        });
        c.addRow(new Object[]{threadId, address, body, date, id, type, 1});
        return c;
    }

    @Before
    public void setUp() {
        SyncCommandIO.stdin = "";
        SyncCommandIO.stdout = null;
        FakeSmsProvider.reset();
        FakeContactsProvider.reset();
        Robolectric.buildContentProvider(FakeSmsProvider.class).create("sms");
        Robolectric.buildContentProvider(FakeContactsProvider.class).create(ContactsContract.AUTHORITY);
    }

    @After
    public void tearDown() {
        FakeSmsProvider.reset();
        FakeContactsProvider.reset();
    }

    // S23-3: getConversations combines messageSelection with THREAD_ID using immutable parenthesized AND + args
    @Test
    public void getConversationsCombinesBaseSelectionAndThreadIdWithBoundArgsAcrossLoop() throws Exception {
        FakeSmsProvider.responder = q -> {
            if (Sms.Conversations.CONTENT_URI.equals(q.uri())) {
                MatrixCursor conv = new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});
                conv.addRow(new Object[]{10});
                conv.addRow(new Object[]{20});
                return conv;
            }
            int tid = Integer.parseInt(q.selectionArgs() != null ? q.selectionArgs()[0] : "0");
            return smsRow(tid, "+1555000" + tid, "msg-" + tid, 1_700_000_000_000L, tid, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);
        };

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(sw),
            -1, -1, null, "date DESC",
            false, false, false,
            0, 10, "read = 0 OR type = 1", "date DESC", false);

        assertEquals(3, FakeSmsProvider.queries.size());
        RecordedQuery q1 = FakeSmsProvider.queries.get(1);
        RecordedQuery q2 = FakeSmsProvider.queries.get(2);
        assertEquals("(read = 0 OR type = 1) AND thread_id = ?", q1.selection());
        assertArrayEquals(new String[]{"20"}, q1.selectionArgs());
        assertEquals("(read = 0 OR type = 1) AND thread_id = ?", q2.selection());
        assertArrayEquals(new String[]{"10"}, q2.selectionArgs());

        JSONArray arr = new JSONArray(sw.toString());
        assertEquals(2, arr.length());
        assertEquals(20, arr.getJSONObject(0).getInt("threadid"));
        assertEquals(10, arr.getJSONObject(1).getInt("threadid"));
    }

    @Test
    public void getConversationsUsesPlainThreadIdPlaceholderWhenBaseSelectionEmpty() throws Exception {
        FakeSmsProvider.responder = q -> {
            if (Sms.Conversations.CONTENT_URI.equals(q.uri())) {
                MatrixCursor conv = new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});
                conv.addRow(new Object[]{7});
                return conv;
            }
            return smsRow(7, "+15550007", "hi", 1_700_000_000_000L, 1, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);
        };

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(sw),
            -1, -1, null, "date DESC",
            false, false, false,
            0, 10, "", "date DESC", false);

        RecordedQuery msgQuery = FakeSmsProvider.queries.get(1);
        assertEquals("thread_id = ?", msgQuery.selection());
        assertArrayEquals(new String[]{"7"}, msgQuery.selectionArgs());
    }

    // S23-4: getSortOrder emits LIMIT -1 OFFSET N when limit < 0 && offset >= 0
    @Test
    public void getSortOrderEmitsValidSqliteLimitMinusOneWhenOffsetSetWithoutLimit() {
        assertEquals("date DESC LIMIT -1 OFFSET 5", SmsInboxAPI.getSortOrder("date DESC", 5, -1));
        assertEquals("date DESC LIMIT -1 OFFSET 0", SmsInboxAPI.getSortOrder("date DESC", 0, -1));
        assertEquals("date DESC LIMIT 10 OFFSET 5", SmsInboxAPI.getSortOrder("date DESC", 5, 10));
        assertEquals("date DESC LIMIT 10", SmsInboxAPI.getSortOrder("date DESC", -1, 10));
        assertEquals("date DESC", SmsInboxAPI.getSortOrder("date DESC", -1, -1));
        assertNull(SmsInboxAPI.getSortOrder(null, -1, -1));
    }

    @Test
    public void getConversationsEmitsLimitMinusOneWhenOffsetSetWithoutLimit() throws Exception {
        FakeSmsProvider.responder = q -> new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(sw),
            5, -1, null, "date DESC",
            false, false, false,
            0, 10, null, "date DESC", false);

        assertEquals(1, FakeSmsProvider.queries.size());
        assertEquals("date DESC LIMIT -1 OFFSET 5", FakeSmsProvider.queries.get(0).sortOrder());
    }

    // S23-9: getAllSms combines messageAddress with messageSelection instead of dropping from
    @Test
    public void getAllSmsCombinesMessageSelectionAndAddressFilter() throws Exception {
        FakeSmsProvider.responder = q -> smsRow(1, "+15551234", "match", 1_700_000_000_000L, 1, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getAllSms(app, new JsonWriter(sw), TextBasedSmsColumns.MESSAGE_TYPE_INBOX,
            0, 10, "read = 0 OR type = 1", "%5551234%", "date DESC", false);

        assertEquals(1, FakeSmsProvider.queries.size());
        RecordedQuery q = FakeSmsProvider.queries.get(0);
        assertEquals("(read = 0 OR type = 1) AND address LIKE ?", q.selection());
        assertArrayEquals(new String[]{"%5551234%"}, q.selectionArgs());
    }

    // S23-10: onReceive preserves messageTypeColumn URI when from is supplied
    @Test
    public void onReceivePreservesMessageTypeUriWhenFromFilterSupplied() {
        FakeSmsProvider.responder = q -> new MatrixCursor(new String[]{
            TextBasedSmsColumns.THREAD_ID, TextBasedSmsColumns.ADDRESS, TextBasedSmsColumns.BODY,
            TextBasedSmsColumns.DATE, BaseColumns._ID, TextBasedSmsColumns.TYPE
        });

        Intent sentWithFrom = new Intent()
            .putExtra("type", TextBasedSmsColumns.MESSAGE_TYPE_SENT)
            .putExtra("from", "+15559999");
        SmsInboxAPI.onReceive(new TermuxApiReceiver(), app, sentWithFrom);

        assertEquals(1, FakeSmsProvider.queries.size());
        assertEquals(Sms.Sent.CONTENT_URI, FakeSmsProvider.queries.get(0).uri());
    }

    // S23-11: getConversations closes per-conversation messageCursor even when writeElement throws
    @Test
    public void getConversationsClosesMessageCursorWhenWriteElementThrows() {
        // Missing BODY column triggers IllegalArgumentException in writeElement()
        MatrixCursor brokenMessageCursor = new MatrixCursor(new String[]{
            TextBasedSmsColumns.THREAD_ID, TextBasedSmsColumns.ADDRESS
        });
        brokenMessageCursor.addRow(new Object[]{1, "+1555"});

        FakeSmsProvider.responder = q -> {
            if (Sms.Conversations.CONTENT_URI.equals(q.uri())) {
                MatrixCursor conv = new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});
                conv.addRow(new Object[]{1});
                return conv;
            }
            return brokenMessageCursor;
        };

        assertThrows(IllegalArgumentException.class, () ->
            SmsInboxAPI.getConversations(app, new JsonWriter(new StringWriter()),
                -1, -1, null, "date DESC",
                false, false, false,
                0, 10, null, "date DESC", false)
        );
        assertTrue("Per-conversation messageCursor must be closed on exception",
            brokenMessageCursor.isClosed());
    }

    // S23-12: Guard nullable cursors across getAllSms, getConversations, and getContactNameFromNumber
    @Test
    public void smsInboxHandlesNullCursorsCleanly() throws Exception {
        // Null conversation cursor (flat + nested)
        FakeSmsProvider.responder = q -> null;

        StringWriter flatOut = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(flatOut),
            -1, -1, null, "date DESC",
            false, false, false,
            0, 10, null, "date DESC", false);
        assertEquals(0, new JSONArray(flatOut.toString()).length());

        StringWriter nestedOut = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(nestedOut),
            -1, -1, null, "date DESC",
            false, true, false,
            0, 10, null, "date DESC", false);
        assertEquals(0, new JSONObject(nestedOut.toString()).length());

        // Non-null conversation cursor with null per-thread messageCursor
        FakeSmsProvider.responder = q -> {
            if (Sms.Conversations.CONTENT_URI.equals(q.uri())) {
                MatrixCursor conv = new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});
                conv.addRow(new Object[]{42});
                return conv;
            }
            return null;
        };
        StringWriter nullMsgOut = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(nullMsgOut),
            -1, -1, null, "date DESC",
            false, true, false,
            0, 10, null, "date DESC", false);
        JSONObject nested = new JSONObject(nullMsgOut.toString());
        assertEquals(0, nested.getJSONArray("42").length());

        // Null message cursor in getAllSms
        FakeSmsProvider.responder = q -> null;
        StringWriter allSmsNullOut = new StringWriter();
        SmsInboxAPI.getAllSms(app, new JsonWriter(allSmsNullOut), TextBasedSmsColumns.MESSAGE_TYPE_INBOX,
            0, 10, null, null, "date DESC", false);
        assertEquals(0, new JSONArray(allSmsNullOut.toString()).length());

        // Non-null SMS cursor with null PhoneLookup cursor
        FakeContactsProvider.responder = q -> null;
        FakeSmsProvider.responder = q -> smsRow(1, "+15551111", "hello", 1_700_000_000_000L, 9, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);
        StringWriter lookupNullOut = new StringWriter();
        SmsInboxAPI.getAllSms(app, new JsonWriter(lookupNullOut), TextBasedSmsColumns.MESSAGE_TYPE_INBOX,
            0, 10, null, null, "date DESC", false);
        JSONArray msgs = new JSONArray(lookupNullOut.toString());
        assertEquals(1, msgs.length());
        assertFalse(msgs.getJSONObject(0).has("sender"));
        assertEquals("hello", msgs.getJSONObject(0).getString("body"));
    }

    @Test
    public void conversationMessageSelectionRejectsThreadIdWithNoWhitespaceOrMixedCase() {
        for (String selection : List.of("thread_id=4", "(THREAD_ID)=4", "read=0\nOR sms.thread_id=4")) {
            var error = assertThrows(IllegalArgumentException.class, () ->
                SmsInboxAPI.getConversations(app, new JsonWriter(new StringWriter()),
                    -1, -1, null, "date DESC",
                    false, false, false, 0, 10, selection, "date DESC", false));
            assertTrue(error.getMessage().contains("'message-selection'"));
        }
        assertTrue(FakeSmsProvider.queries.isEmpty());
    }

    @Test
    public void failedAndQueuedSmsUseBoundTypeFilterAndSkipEmptyContactLookup() throws Exception {
        FakeContactsProvider.responder = q -> { throw new AssertionError("Empty address must not query contacts"); };
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            for (int type : new int[]{TextBasedSmsColumns.MESSAGE_TYPE_FAILED, TextBasedSmsColumns.MESSAGE_TYPE_QUEUED}) {
                String name = type == TextBasedSmsColumns.MESSAGE_TYPE_FAILED ? "failed" : "queued";
                String typeArg = Integer.toString(type);
                FakeSmsProvider.responder = query -> {
                    assertEquals(Sms.CONTENT_URI, query.uri());
                    assertEquals("(read = 0 OR read = 1) AND address LIKE ? AND type = ?", query.selection());
                    assertArrayEquals(new String[]{"%", typeArg}, query.selectionArgs());
                    return smsRow(1, "", "message", 1_700_000_000_000L, 1, type);
                };
                SmsInboxAPI.onReceive(new TermuxApiReceiver(), app,
                    new Intent().putExtra("type", type).putExtra("from", "%")
                        .putExtra("message-selection", "read = 0 OR read = 1"));
                JSONObject message = new JSONArray(SyncCommandIO.stdout).getJSONObject(0);
                assertEquals(name, message.getString("type"));
                assertFalse(message.has("sender"));
                assertTrue(message.getString("received").matches("2023-[0-9]{2}-[0-9]{2} [0-9:]{8}"));
            }
        } finally {
            Locale.setDefault(previous);
        }
    }

    // S23-14: ContactListAPI guards null phones and contacts cursors
    @Test
    public void contactListHandlesNullCursorsWithBalancedJsonArray() throws Exception {
        // Both cursors null
        FakeContactsProvider.responder = q -> null;
        StringWriter sw1 = new StringWriter();
        ContactListAPI.listContacts(app, new JsonWriter(sw1));
        assertEquals(0, new JSONArray(sw1.toString()).length());

        // Phones non-null, contacts cursor null
        FakeContactsProvider.responder = q -> {
            if (Phone.CONTENT_URI.equals(q.uri())) {
                MatrixCursor phones = new MatrixCursor(new String[]{Phone.NUMBER, Phone.CONTACT_ID});
                phones.addRow(new Object[]{"+15551111", 1});
                return phones;
            }
            return null;
        };
        StringWriter sw2 = new StringWriter();
        ContactListAPI.listContacts(app, new JsonWriter(sw2));
        assertEquals(0, new JSONArray(sw2.toString()).length());
    }

    // S23-15: ContactListAPI preserves all phone numbers per contact in order, deduplicating exact duplicates
    @Test
    public void contactListEmitsAllUniquePhoneNumbersPerContactInOrder() throws Exception {
        FakeContactsProvider.responder = q -> {
            if (Phone.CONTENT_URI.equals(q.uri())) {
                MatrixCursor phones = new MatrixCursor(new String[]{Phone.NUMBER, Phone.CONTACT_ID});
                phones.addRow(new Object[]{"+1-111", 1});
                phones.addRow(new Object[]{"+1-222", 1});
                phones.addRow(new Object[]{"+1-111", 1}); // exact duplicate
                phones.addRow(new Object[]{"+1-333", 1});
                phones.addRow(new Object[]{"+2-999", 2});
                return phones;
            }
            if (ContactsContract.Contacts.CONTENT_URI.equals(q.uri())) {
                MatrixCursor contacts = new MatrixCursor(new String[]{
                    BaseColumns._ID, ContactsContract.Contacts.DISPLAY_NAME
                });
                contacts.addRow(new Object[]{1, "Alice"});
                contacts.addRow(new Object[]{2, "Bob"});
                return contacts;
            }
            return null;
        };

        StringWriter sw = new StringWriter();
        ContactListAPI.listContacts(app, new JsonWriter(sw));
        JSONArray arr = new JSONArray(sw.toString());

        assertEquals(4, arr.length());
        assertEquals("Alice", arr.getJSONObject(0).getString("name"));
        assertEquals("+1-111", arr.getJSONObject(0).getString("number"));
        assertEquals("Alice", arr.getJSONObject(1).getString("name"));
        assertEquals("+1-222", arr.getJSONObject(1).getString("number"));
        assertEquals("Alice", arr.getJSONObject(2).getString("name"));
        assertEquals("+1-333", arr.getJSONObject(2).getString("number"));
        assertEquals("Bob", arr.getJSONObject(3).getString("name"));
        assertEquals("+2-999", arr.getJSONObject(3).getString("number"));
    }

    // S23-17: SmsSendAPI writes explicit errors to stdout for missing/empty recipients or missing SIM slot
    @Test
    public void smsSendWritesExplicitErrorsOnMissingRecipientsOrUnknownSimSlot() {
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        SyncCommandIO.stdin = "hello";

        SmsSendAPI.onReceive(receiver, app, new Intent());
        assertNotNull(SyncCommandIO.stdout);
        assertTrue("Missing recipients should write explicit error, got: " + SyncCommandIO.stdout,
            SyncCommandIO.stdout.contains("No recipient"));

        SyncCommandIO.stdout = null;
        SmsSendAPI.onReceive(receiver, app, new Intent().putExtra("recipients", new String[0]));
        assertNotNull(SyncCommandIO.stdout);
        assertTrue("Empty recipients should write explicit error, got: " + SyncCommandIO.stdout,
            SyncCommandIO.stdout.contains("No recipient"));

        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        shadowOf(sm).setActiveSubscriptionInfoList(Collections.emptyList());

        SyncCommandIO.stdout = null;
        SmsSendAPI.onReceive(receiver, app, new Intent()
            .putExtra("recipients", new String[]{"+15551234"})
            .putExtra("slot", 9));
        assertNotNull(SyncCommandIO.stdout);
        assertTrue("Unknown SIM slot should write explicit error, got: " + SyncCommandIO.stdout,
            SyncCommandIO.stdout.contains("Sim slot 9 not found"));
    }

    @Test
    public void smsSendRejectsEmptyBodyAndEntireBatchWithBlankRecipient() {
        var receiver = new TermuxApiReceiver();
        var manager = shadowOf(app.getSystemService(SmsManager.class));
        SmsSendAPI.onReceive(receiver, app, new Intent().putExtra("recipients", new String[]{"+15551234"}));
        assertTrue(SyncCommandIO.stdout.contains("message must not be empty"));
        for (String invalid : new String[]{null, " \t "}) {
            SyncCommandIO.stdin = "hello";
            SmsSendAPI.onReceive(receiver, app, new Intent().putExtra("recipients", new String[]{"+15551234", invalid}));
            assertTrue(SyncCommandIO.stdout.contains("Recipient must not be blank"));
            assertNull(manager.getLastSentMultipartTextMessageParams());
        }
    }

    @Test
    public void smsSendUsesContextServiceAndItsMatchingSubscription() {
        SmsManager manager = app.getSystemService(SmsManager.class);
        assertSame(manager, SmsSendAPI.getSmsManager(app, new Intent()));
        shadowOf(app.getSystemService(SubscriptionManager.class)).setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder().setId(14).setSimSlotIndex(1).buildSubscriptionInfo());
        SmsManager subscription = manager.createForSubscriptionId(14);
        SyncCommandIO.stdin = "hello";
        var request = new Intent().putExtra("recipients", new String[]{"+15551234"}).putExtra("slot", 1);
        SmsSendAPI.onReceive(new TermuxApiReceiver(), app, request);
        assertEquals("", SyncCommandIO.stdout);
        var sent = shadowOf(subscription).getLastSentMultipartTextMessageParams();
        assertNotNull(sent);
        assertEquals("+15551234", sent.getDestinationAddress());
        assertEquals(List.of("hello"), sent.getParts());

        String smsService = app.getSystemServiceName(SmsManager.class);
        Context noSms = new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                return smsService.equals(name) ? null : super.getSystemService(name);
            }
        };
        SmsSendAPI.onReceive(new TermuxApiReceiver(), noSms, request);
        assertTrue(SyncCommandIO.stdout.contains("SmsManager not supported"));
    }
}
