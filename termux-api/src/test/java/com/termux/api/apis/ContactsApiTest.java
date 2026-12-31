package com.termux.api.apis;

import android.app.Application;
import android.database.MatrixCursor;
import android.provider.BaseColumns;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.util.JsonWriter;

import org.json.JSONArray;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.StringWriter;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class ContactsApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    private final QueryProvider contacts = QueryProvider.install(ContactsContract.AUTHORITY);

    // S23-14: ContactListAPI guards null phones and contacts cursors
    @Test
    public void contactListHandlesNullCursorsWithBalancedJsonArray() throws Exception {
        // Both cursors null
        contacts.responder = q -> null;
        StringWriter sw1 = new StringWriter();
        ContactListAPI.listContacts(app, new JsonWriter(sw1));
        assertEquals(0, new JSONArray(sw1.toString()).length());

        // Phones non-null, contacts cursor null
        contacts.responder = q -> {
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
        contacts.responder = q -> {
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
}
