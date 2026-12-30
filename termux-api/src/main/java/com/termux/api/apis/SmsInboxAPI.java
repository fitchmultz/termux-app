package com.termux.api.apis;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract.PhoneLookup;
import android.provider.Telephony.Sms;
import android.provider.Telephony.Sms.Conversations;
import android.provider.Telephony.TextBasedSmsColumns;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static android.provider.Telephony.TextBasedSmsColumns.*;

import androidx.annotation.Nullable;

/**
 * **See Also:**
 * - https://developer.android.com/reference/android/provider/Telephony
 * - https://developer.android.com/reference/android/provider/Telephony.Sms.Conversations
 * - https://developer.android.com/reference/android/provider/Telephony.TextBasedSmsColumns
 * - https://developer.android.com/reference/android/provider/BaseColumns
 */
public class SmsInboxAPI {

    private static final String[] DISPLAY_NAME_PROJECTION = {PhoneLookup.DISPLAY_NAME};
    private static final Pattern THREAD_ID_PATTERN =
            Pattern.compile("\\b" + Pattern.quote(THREAD_ID) + "\\b", Pattern.CASE_INSENSITIVE);

    private static final String LOG_TAG = "SmsInboxAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String value;

        final boolean conversationList = intent.getBooleanExtra("conversation-list", false);

        final boolean conversationReturnMultipleMessages = intent.getBooleanExtra("conversation-return-multiple-messages", false);
        final boolean conversationReturnNestedView = intent.getBooleanExtra("conversation-return-nested-view", false);
        final boolean conversationReturnNoOrderReverse = intent.getBooleanExtra("conversation-return-no-order-reverse", false);

        final int conversationOffset = intent.getIntExtra("conversation-offset", -1);
        final int conversationLimit = intent.getIntExtra("conversation-limit", -1);
        final String conversationSelection = intent.getStringExtra("conversation-selection");

        /*
           NOTE: When conversation or messages are queried from the Android database, first the
           sort order is applied, and then any offset and limit values are used to filter the
           entries. Since the default sort order is 'date DESC', Android returns the latest dated
           conversations or messages first, but the API reverses the order by default (with
           `Cursor.moveToLast()`/`Cursor.moveToPrevious()`) so that  the latest entries are printed
           at the end. If the order should not be reversed, then pass the respective
           `*-return-no-order-reverse` extras.
         */
        value = intent.getStringExtra("conversation-sort-order");
        if (value == null || value.isEmpty()) {
            value = "date DESC";
        }
        final String conversationSortOrder = value;


        final int messageOffset = intent.getIntExtra("offset", 0);
        final int messageLimit = intent.getIntExtra("limit", 10);
        final int messageTypeColumn = intent.getIntExtra("type", TextBasedSmsColumns.MESSAGE_TYPE_INBOX);
        final String messageSelection = intent.getStringExtra("message-selection");

        value = intent.getStringExtra("from");
        if (value == null || value.isEmpty()) {
            value = null;
        }
        final String messageAddress = value;

        value = intent.getStringExtra("message-sort-order");
        if (value == null || value.isEmpty()) {
            value = "date DESC";
        }
        final String messageSortOrder = value;

        final boolean messageReturnNoOrderReverse = intent.getBooleanExtra("message-return-no-order-reverse", false);

        ResultReturner.returnData(apiReceiver, context, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                if (conversationList) {
                    getConversations(context, out,
                            conversationOffset, conversationLimit,
                            conversationSelection,
                            conversationSortOrder,
                            conversationReturnMultipleMessages,conversationReturnNestedView,
                            conversationReturnNoOrderReverse,
                            messageOffset, messageLimit,
                            messageSelection,
                            messageSortOrder,
                            messageReturnNoOrderReverse);
                } else {
                    getAllSms(context, out, messageTypeColumn,
                            messageOffset, messageLimit,
                            messageSelection, messageAddress,
                            messageSortOrder,
                            messageReturnNoOrderReverse);
                }
            }
        });
    }

    public static void getConversations(Context context, JsonWriter out,
                                        int conversationOffset, int conversationLimit,
                                        String conversationSelection,
                                        String conversationSortOrder,
                                        boolean conversationReturnMultipleMessages, boolean conversationReturnNestedView,
                                        boolean conversationReturnNoOrderReverse,
                                        int messageOffset, int messageLimit,
                                        String messageSelection,
                                        String messageSortOrder,
                                        boolean messageReturnNoOrderReverse) throws IOException {
        ContentResolver cr = context.getContentResolver();

        // `THREAD_ID` is used to select messages for a conversation, so do not allow caller to pass it.
        if (messageSelection != null && THREAD_ID_PATTERN.matcher(messageSelection).find()) {
            throw new IllegalArgumentException(
                    "The 'message-selection' cannot contain '" + THREAD_ID + "': `" + messageSelection + "`");
        }

        conversationSortOrder = getSortOrder(conversationSortOrder, conversationOffset, conversationLimit);
        messageSortOrder = getSortOrder(messageSortOrder, messageOffset, messageLimit);

        final String baseMessageSelection = (messageSelection == null || messageSelection.isEmpty())
                ? null : messageSelection;
        final String threadMessageSelection = baseMessageSelection == null
                ? THREAD_ID + " = ?"
                : "(" + baseMessageSelection + ") AND " + THREAD_ID + " = ?";

        int index;
        try (Cursor conversationCursor = cr.query(Conversations.CONTENT_URI,
                null, conversationSelection, null, conversationSortOrder)) {
            if (conversationReturnNestedView) {
                out.beginObject();
            } else {
                out.beginArray();
            }
            if (conversationCursor != null) {
                int conversationCount = conversationCursor.getCount();
                if (conversationReturnNoOrderReverse) {
                    conversationCursor.moveToFirst();
                } else {
                    conversationCursor.moveToLast();
                }

                Map<String, String> nameCache = new HashMap<>();
                SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

                for (int i = 0; i < conversationCount; i++) {
                    index = conversationCursor.getColumnIndex(THREAD_ID);
                    if (index < 0) {
                        if (conversationReturnNoOrderReverse) {
                            conversationCursor.moveToNext();
                        } else {
                            conversationCursor.moveToPrevious();
                        }
                        continue;
                    }

                    int id = conversationCursor.getInt(index);

                    if (conversationReturnNestedView) {
                        out.name(String.valueOf(id));
                        out.beginArray();
                    }

                    String[] messageSelectionArgs = new String[]{String.valueOf(id)};
                    try (Cursor messageCursor = cr.query(Sms.CONTENT_URI, null,
                            threadMessageSelection, messageSelectionArgs,
                            messageSortOrder)) {
                        if (messageCursor != null) {
                            int messageCount = messageCursor.getCount();
                            if (messageCount > 0) {
                                if (conversationReturnMultipleMessages) {
                                    if (messageReturnNoOrderReverse) {
                                        messageCursor.moveToFirst();
                                    } else {
                                        messageCursor.moveToLast();
                                    }

                                    for (int j = 0; j < messageCount; j++) {
                                        writeElement(messageCursor, out, nameCache, context, dateFormat);

                                        if (messageReturnNoOrderReverse) {
                                            messageCursor.moveToNext();
                                        } else {
                                            messageCursor.moveToPrevious();
                                        }
                                    }
                                } else {
                                    messageCursor.moveToFirst();
                                    writeElement(messageCursor, out, nameCache, context, dateFormat);
                                }
                            }
                        }
                    }

                    if (conversationReturnNestedView) {
                        out.endArray();
                    }

                    if (conversationReturnNoOrderReverse) {
                        conversationCursor.moveToNext();
                    } else {
                        conversationCursor.moveToPrevious();
                    }
                }
            }
            if (conversationReturnNestedView) {
                out.endObject();
            } else {
                out.endArray();
            }
        }
    }

    private static void writeElement(Cursor c, JsonWriter out, Map<String, String> nameCache,
                                     Context context, SimpleDateFormat dateFormat) throws IOException {
        int index;
        int threadID = c.getInt(c.getColumnIndexOrThrow(THREAD_ID));
        String smsAddress = c.getString(c.getColumnIndexOrThrow(ADDRESS));
        String smsBody = c.getString(c.getColumnIndexOrThrow(BODY));
        long smsReceivedDate = c.getLong(c.getColumnIndexOrThrow(DATE));
        // long smsSentDate = c.getLong(c.getColumnIndexOrThrow(TextBasedSmsColumns.DATE_SENT));
        int smsID = c.getInt(c.getColumnIndexOrThrow("_id"));

        String smsSenderName = getContactNameFromNumber(nameCache, context, smsAddress);
        String messageType = getMessageType(c.getInt(c.getColumnIndexOrThrow(TYPE)));

        out.beginObject();
        out.name("threadid").value(threadID);
        out.name("type").value(messageType);

        index = c.getColumnIndex(READ);
        if (index >= 0) {
            out.name("read").value(c.getInt(index) != 0);
        }

        if (smsSenderName != null) {
            if (messageType.equals("inbox")) {
                out.name("sender").value(smsSenderName);
            } else {
                out.name("sender").value("You");
            }
        }

        out.name("address").value(smsAddress);
        // Deprecated: Address can be a name like service provider instead of a number.
        out.name("number").value(smsAddress);

        out.name("received").value(dateFormat.format(new Date(smsReceivedDate)));
        // if (Math.abs(smsReceivedDate - smsSentDate) >= 60000) {
        // out.write(" (sent ");
        // out.write(dateFormat.format(new Date(smsSentDate)));
        // out.write(")");
        // }
        out.name("body").value(smsBody);
        out.name("_id").value(smsID);

        out.endObject();
    }


    public static void getAllSms(Context context, JsonWriter out,
                                 int messageType,
                                 int messageOffset, int messageLimit,
                                 String messageSelection, String messageAddress,
                                 String messageSortOrder,
                                 boolean messageReturnNoOrderReverse) throws IOException {
        ContentResolver cr = context.getContentResolver();

        List<String> filters = new ArrayList<>();
        List<String> args = new ArrayList<>();
        if (messageAddress != null && !messageAddress.isEmpty()) {
            filters.add(ADDRESS + " LIKE ?");
            args.add(messageAddress);
        }
        if (messageType == MESSAGE_TYPE_FAILED || messageType == MESSAGE_TYPE_QUEUED) {
            filters.add(TYPE + " = ?");
            args.add(Integer.toString(messageType));
        }
        if (!filters.isEmpty()) {
            if (messageSelection != null && !messageSelection.isEmpty()) filters.addFirst("(" + messageSelection + ")");
            messageSelection = String.join(" AND ", filters);
        }

        messageSortOrder = getSortOrder(messageSortOrder, messageOffset, messageLimit);

        try (Cursor messageCursor = cr.query(typeToContentURI(messageType), null,
                messageSelection, args.isEmpty() ? null : args.toArray(String[]::new),
                messageSortOrder)) {
            out.beginArray();
            if (messageCursor != null) {
                int messageCount = messageCursor.getCount();
                if (messageReturnNoOrderReverse) {
                    messageCursor.moveToFirst();
                } else {
                    messageCursor.moveToLast();
                }

                Map<String, String> nameCache = new HashMap<>();
                SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

                for (int i = 0; i < messageCount; i++) {
                    writeElement(messageCursor, out, nameCache, context, dateFormat);

                    if (messageReturnNoOrderReverse) {
                        messageCursor.moveToNext();
                    } else {
                        messageCursor.moveToPrevious();
                    }
                }
            }
            out.endArray();
        }
    }

    private static String getContactNameFromNumber(Map<String, String> cache, Context context, String number) {
        if (number == null || number.isEmpty()) {
            return null;
        }
        if (cache.containsKey(number)) {
            return cache.get(number);
        }

        int index;
        Uri contactUri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor c = context.getContentResolver().query(contactUri, DISPLAY_NAME_PROJECTION, null, null, null)) {
            String name = null;
            if (c != null && c.moveToFirst()) {
                index = c.getColumnIndex(PhoneLookup.DISPLAY_NAME);
                if (index >= 0) {
                    name = c.getString(index);
                }
            }

            cache.put(number, name);
            return name;
        }
    }

    private static String getMessageType(int type) {
        switch (type)
        {
            case TextBasedSmsColumns.MESSAGE_TYPE_INBOX:
                return "inbox";
            case TextBasedSmsColumns.MESSAGE_TYPE_SENT:
                return "sent";
            case TextBasedSmsColumns.MESSAGE_TYPE_DRAFT:
                return "draft";
            case TextBasedSmsColumns.MESSAGE_TYPE_FAILED:
                return "failed";
            case TextBasedSmsColumns.MESSAGE_TYPE_QUEUED:
                return "queued";
            case TextBasedSmsColumns.MESSAGE_TYPE_OUTBOX:
                return "outbox";
            default:
                return "";
        }
    }

    private static Uri typeToContentURI(int type) {
        switch (type) {
            case TextBasedSmsColumns.MESSAGE_TYPE_SENT:
                return Sms.Sent.CONTENT_URI;
            case TextBasedSmsColumns.MESSAGE_TYPE_DRAFT:
                return Sms.Draft.CONTENT_URI;
            case TextBasedSmsColumns.MESSAGE_TYPE_OUTBOX:
                return Sms.Outbox.CONTENT_URI;
            case TextBasedSmsColumns.MESSAGE_TYPE_INBOX:
                return Sms.Inbox.CONTENT_URI;
            case TextBasedSmsColumns.MESSAGE_TYPE_ALL:
            default:
                return Sms.CONTENT_URI;
        }
    }

    @Nullable
    static String getSortOrder(String sortOrder, int offset, int limit) {
        if (sortOrder == null) {
            sortOrder = "";
        }
        if (limit >= 0) {
            sortOrder += " LIMIT " + limit;
            if (offset >= 0) {
                sortOrder += " OFFSET " + offset;
            }
        } else if (offset >= 0) {
            sortOrder += " LIMIT -1 OFFSET " + offset;
        }
        if (sortOrder.isEmpty()) {
            sortOrder = null;
        }
        return sortOrder;
    }

}
