package com.termux.api.apis;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.provider.BaseColumns;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ContactListAPI {

    private static final String LOG_TAG = "ContactListAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                listContacts(context, out);
            }
        });
    }

    static void listContacts(Context context, JsonWriter out) throws Exception {
        ContentResolver cr = context.getContentResolver();

        Map<String, List<String>> contactIdToNumbersMap = new HashMap<>();
        String[] projection = {Phone.NUMBER, Phone.CONTACT_ID};
        String selection = Phone.CONTACT_ID + " IS NOT NULL AND " + Phone.NUMBER + " IS NOT NULL";
        try (Cursor phones = cr.query(Phone.CONTENT_URI, projection, selection, null, null)) {
            if (phones != null) {
                int phoneNumberIdx = phones.getColumnIndexOrThrow(Phone.NUMBER);
                int phoneContactIdIdx = phones.getColumnIndexOrThrow(Phone.CONTACT_ID);
                while (phones.moveToNext()) {
                    String number = phones.getString(phoneNumberIdx);
                    String contactId = phones.getString(phoneContactIdIdx);
                    if (contactId != null && number != null) {
                        List<String> numbers = contactIdToNumbersMap.computeIfAbsent(contactId, k -> new ArrayList<>());
                        if (!numbers.contains(number)) {
                            numbers.add(number);
                        }
                    }
                }
            }
        }

        out.beginArray();
        try (Cursor cursor = cr.query(ContactsContract.Contacts.CONTENT_URI, null, null, null, ContactsContract.Contacts.DISPLAY_NAME)) {
            if (cursor != null) {
                int contactDisplayNameIdx = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME);
                int contactIdIdx = cursor.getColumnIndex(BaseColumns._ID);

                while (contactIdIdx >= 0 && cursor.moveToNext()) {
                    String contactId = cursor.getString(contactIdIdx);
                    List<String> numbers = contactId != null ? contactIdToNumbersMap.get(contactId) : null;
                    if (numbers != null) {
                        String contactName = cursor.getString(contactDisplayNameIdx);
                        for (String number : numbers) {
                            out.beginObject().name("name").value(contactName).name("number").value(number).endObject();
                        }
                    }
                }
            }
        } finally {
            out.endArray();
        }
    }
}
