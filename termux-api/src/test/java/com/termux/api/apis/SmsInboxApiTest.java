package com.termux.api.apis;

import android.app.Application;
import android.content.Intent;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.provider.BaseColumns;
import android.provider.ContactsContract;
import android.provider.Telephony.Sms;
import android.provider.Telephony.TextBasedSmsColumns;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.StringWriter;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class SmsInboxApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    private final QueryProvider sms = QueryProvider.install("sms");
    private final QueryProvider contacts = QueryProvider.install(ContactsContract.AUTHORITY);

    @After public void clearResults() {
        CapturingResultReturner.reset();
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

    @Test
    public void conversationsKeepEachThreadSeparateWithOrWithoutAMessageFilter() throws Exception {
        try (SQLiteDatabase messages = SQLiteDatabase.createInMemory(new SQLiteDatabase.OpenParams.Builder().build())) {
            messages.execSQL("CREATE TABLE sms (thread_id INTEGER, address TEXT, body TEXT, "
                + "date INTEGER, _id INTEGER, type INTEGER, read INTEGER)");
            messages.execSQL("INSERT INTO sms VALUES "
                + "(10, '', 'unread', 1, 1, 1, 0), (20, '', 'inbox', 2, 2, 1, 1), (10, '', 'sent', 3, 3, 2, 1)");
            sms.responder = q -> {
                if (Sms.Conversations.CONTENT_URI.equals(q.uri())) {
                    var conversations = new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});
                    conversations.addRow(new Object[]{10});
                    conversations.addRow(new Object[]{20});
                    return conversations;
                }
                return messages.query("sms", null, q.selection(), q.selectionArgs(), null, null, q.sortOrder());
            };

            for (String selection : List.of("", "read = 0 OR type = 1")) {
                sms.queries.clear();
                var output = new StringWriter();
                SmsInboxAPI.getConversations(app, new JsonWriter(output),
                    -1, -1, null, "date DESC", true, true, false,
                    0, 10, selection, "date DESC", false);

                var threads = new JSONObject(output.toString());
                JSONArray first = threads.getJSONArray("10");
                JSONArray second = threads.getJSONArray("20");
                assertArrayEquals(new String[]{"20"}, sms.queries.get(1).selectionArgs());
                assertArrayEquals(new String[]{"10"}, sms.queries.get(2).selectionArgs());
                assertEquals(selection.isEmpty() ? 2 : 1, first.length());
                assertEquals("unread", first.getJSONObject(0).getString("body"));
                assertEquals(1, second.length());
                assertEquals("inbox", second.getJSONObject(0).getString("body"));
            }
        }
    }

    @Test
    public void getConversationsEmitsLimitMinusOneWhenOffsetSetWithoutLimit() throws Exception {
        sms.responder = q -> new MatrixCursor(new String[]{TextBasedSmsColumns.THREAD_ID});

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getConversations(app, new JsonWriter(sw),
            5, -1, null, "date DESC",
            false, false, false,
            0, 10, null, "date DESC", false);

        assertEquals(1, sms.queries.size());
        assertEquals("date DESC LIMIT -1 OFFSET 5", sms.queries.get(0).sortOrder());
    }

    // S23-9: getAllSms combines messageAddress with messageSelection instead of dropping from
    @Test
    public void getAllSmsCombinesMessageSelectionAndAddressFilter() throws Exception {
        sms.responder = q -> smsRow(1, "+15551234", "match", 1_700_000_000_000L, 1, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);

        StringWriter sw = new StringWriter();
        SmsInboxAPI.getAllSms(app, new JsonWriter(sw), TextBasedSmsColumns.MESSAGE_TYPE_INBOX,
            0, 10, "read = 0 OR type = 1", "%5551234%", "date DESC", false);

        assertEquals(1, sms.queries.size());
        QueryProvider.RecordedQuery q = sms.queries.get(0);
        assertEquals("(read = 0 OR type = 1) AND address LIKE ?", q.selection());
        assertArrayEquals(new String[]{"%5551234%"}, q.selectionArgs());
    }

    // S23-10: onReceive preserves messageTypeColumn URI when from is supplied
    @Test
    public void onReceivePreservesMessageTypeUriWhenFromFilterSupplied() {
        sms.responder = q -> new MatrixCursor(new String[]{
            TextBasedSmsColumns.THREAD_ID, TextBasedSmsColumns.ADDRESS, TextBasedSmsColumns.BODY,
            TextBasedSmsColumns.DATE, BaseColumns._ID, TextBasedSmsColumns.TYPE
        });

        Intent sentWithFrom = new Intent()
            .putExtra("type", TextBasedSmsColumns.MESSAGE_TYPE_SENT)
            .putExtra("from", "+15559999");
        SmsInboxAPI.onReceive(new TermuxApiReceiver(), app, sentWithFrom);

        assertEquals(1, sms.queries.size());
        assertEquals(Sms.Sent.CONTENT_URI, sms.queries.get(0).uri());
    }

    // S23-11: getConversations closes per-conversation messageCursor even when writeElement throws
    @Test
    public void getConversationsClosesMessageCursorWhenWriteElementThrows() {
        // Missing BODY column triggers IllegalArgumentException in writeElement()
        MatrixCursor brokenMessageCursor = new MatrixCursor(new String[]{
            TextBasedSmsColumns.THREAD_ID, TextBasedSmsColumns.ADDRESS
        });
        brokenMessageCursor.addRow(new Object[]{1, "+1555"});

        sms.responder = q -> {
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
        sms.responder = q -> null;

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
        sms.responder = q -> {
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
        sms.responder = q -> null;
        StringWriter allSmsNullOut = new StringWriter();
        SmsInboxAPI.getAllSms(app, new JsonWriter(allSmsNullOut), TextBasedSmsColumns.MESSAGE_TYPE_INBOX,
            0, 10, null, null, "date DESC", false);
        assertEquals(0, new JSONArray(allSmsNullOut.toString()).length());

        // Non-null SMS cursor with null PhoneLookup cursor
        contacts.responder = q -> null;
        sms.responder = q -> smsRow(1, "+15551111", "hello", 1_700_000_000_000L, 9, TextBasedSmsColumns.MESSAGE_TYPE_INBOX);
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
        assertTrue(sms.queries.isEmpty());
    }

    @Test
    public void failedAndQueuedSmsUseBoundTypeFilterAndSkipEmptyContactLookup() throws Exception {
        contacts.responder = q -> { throw new AssertionError("Empty address must not query contacts"); };
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            for (int type : new int[]{TextBasedSmsColumns.MESSAGE_TYPE_FAILED, TextBasedSmsColumns.MESSAGE_TYPE_QUEUED}) {
                CapturingResultReturner.reset();
                String name = type == TextBasedSmsColumns.MESSAGE_TYPE_FAILED ? "failed" : "queued";
                String typeArg = Integer.toString(type);
                sms.responder = query -> {
                    assertEquals(Sms.CONTENT_URI, query.uri());
                    assertEquals("(read = 0 OR read = 1) AND address LIKE ? AND type = ?", query.selection());
                    assertArrayEquals(new String[]{"%", typeArg}, query.selectionArgs());
                    return smsRow(1, "", "message", 1_700_000_000_000L, 1, type);
                };
                SmsInboxAPI.onReceive(new TermuxApiReceiver(), app,
                    new Intent().putExtra("type", type).putExtra("from", "%")
                        .putExtra("message-selection", "read = 0 OR read = 1"));
                JSONObject message = new JSONArray(CapturingResultReturner.singleOutput()).getJSONObject(0);
                assertEquals(name, message.getString("type"));
                assertFalse(message.has("sender"));
                assertTrue(message.getString("received").matches("2023-[0-9]{2}-[0-9]{2} [0-9:]{8}"));
            }
        } finally {
            Locale.setDefault(previous);
        }
    }
}
