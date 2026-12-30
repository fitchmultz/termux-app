package com.termux.api.apis;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.nfc.FormatException;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.os.Bundle;
import android.util.JsonWriter;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

public class NfcAPI {

    private static final String LOG_TAG = "NfcAPI";

    public static void onReceive(final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        Intent activityIntent = new Intent(context, NfcActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Bundle extras = intent.getExtras();
        if (extras != null) activityIntent.putExtras(extras);
        context.startActivity(activityIntent);
    }

    public static class NfcActivity extends AppCompatActivity {

        private static final String STATE_REQUEST = "request";
        private Intent requestIntent;
        private NfcAdapter adapter;
        private boolean foregroundDispatchEnabled;

        @Override
        protected void onCreate(@Nullable Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            // Keep the CLI socket extras together, separate from NFC discovery intents.
            requestIntent = savedInstanceState == null ? getIntent()
                : savedInstanceState.getParcelable(STATE_REQUEST, Intent.class);
            if (requestIntent == null) finish();
            else handleImmediateRequest();
        }

        @Override
        protected void onSaveInstanceState(Bundle outState) {
            super.onSaveInstanceState(outState);
            outState.putParcelable(STATE_REQUEST, requestIntent);
        }

        @Override
        protected void onResume() {
            super.onResume();
            if (requestIntent == null || isFinishing()) return;

            adapter = NfcAdapter.getDefaultAdapter(this);
            if (adapter == null || !adapter.isEnabled()) {
                finishWithStatus();
                return;
            }

            Intent target = new Intent(this, NfcActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, target,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            adapter.enableForegroundDispatch(this, pendingIntent, null, null);
            foregroundDispatchEnabled = true;
        }

        // Foreground dispatch still delivers ACTION_TAG_DISCOVERED for unformatted tags.
        @SuppressWarnings("deprecation")
        private static boolean isNfcDiscoveryAction(@Nullable String action) {
            return NfcAdapter.ACTION_TAG_DISCOVERED.equals(action)
                    || NfcAdapter.ACTION_NDEF_DISCOVERED.equals(action)
                    || NfcAdapter.ACTION_TECH_DISCOVERED.equals(action);
        }

        @Override
        protected void onNewIntent(Intent intent) {
            super.onNewIntent(intent);
            String action = intent.getAction();
            if (isNfcDiscoveryAction(action)) {
                if (requestIntent == null) return;
                Intent request = requestIntent;
                requestIntent = null;
                postResult(request, intent);
                finish();
            } else if (action == null) {
                // singleTop also routes a new CLI invocation to this activity when it is on top.
                if (requestIntent != null) {
                    cancelRequest("Superseded by a new NFC request");
                }
                setIntent(intent);
                requestIntent = intent;
                handleImmediateRequest();
            }
        }

        @Override
        protected void onPause() {
            if (adapter != null && foregroundDispatchEnabled) {
                foregroundDispatchEnabled = false;
                adapter.disableForegroundDispatch(this);
            }
            super.onPause();
        }

        @Override
        protected void onDestroy() {
            try {
                if (requestIntent != null && isFinishing() && !isChangingConfigurations()) {
                    cancelRequest("NFC activity closed before discovering a tag");
                }
            } finally {
                super.onDestroy();
            }
        }

        private void cancelRequest(String description) {
            Intent request = requestIntent;
            requestIntent = null;
            ResultReturner.returnData(getApplicationContext(), request, new ResultReturner.ResultJsonWriter() {
                @Override public void writeJson(JsonWriter out) throws IOException {
                    writeError(out, "Canceled", description);
                }
            });
        }

        private void handleImmediateRequest() {
            if (isStatusRequest(requestIntent)) {
                finishWithStatus();
                return;
            }
            RequestError error = validateRequest(requestIntent);
            if (error != null) {
                finishWithError(error.error(), error.description());
            }
        }

        private static boolean isStatusRequest(Intent request) {
            String mode = request.getStringExtra("mode");
            return mode == null || mode.equals("noData");
        }

        @Nullable
        private static RequestError validateRequest(Intent request) {
            String mode = request.getStringExtra("mode");
            if (mode == null || mode.equals("noData")) return null;
            String param = request.getStringExtra("param");
            return switch (mode) {
                case "write" -> {
                    if (!"text".equals(param)) {
                        yield new RequestError("Wrong Params", "Should be text for TAG");
                    }
                    if (request.getStringExtra("value") == null) {
                        yield new RequestError("exception", "Missing NFC text value");
                    }
                    yield null;
                }
                case "read" -> {
                    if (param == null || "short".equals(param) || "noData".equals(param) || "full".equals(param)) {
                        yield null;
                    }
                    yield new RequestError("Wrong Params", "Should be correct param value");
                }
                default -> new RequestError("Wrong Params", "Should be correct mode value");
            };
        }

        private void finishWithStatus() {
            Intent request = requestIntent;
            requestIntent = null;
            ResultReturner.returnData(this, request, new ResultReturner.ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws IOException {
                    NfcAdapter currentAdapter = NfcAdapter.getDefaultAdapter(NfcActivity.this);
                    out.beginObject();
                    out.name("nfcPresent").value(currentAdapter != null);
                    if (currentAdapter != null) out.name("nfcActive").value(currentAdapter.isEnabled());
                    out.endObject();
                }
            });
            finish();
        }

        private void finishWithError(String error, String description) {
            Intent request = requestIntent;
            requestIntent = null;
            ResultReturner.returnData(this, request, new ResultReturner.ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws IOException {
                    writeError(out, error, description);
                }
            });
            finish();
        }

        private void postResult(Intent request, Intent discovery) {
            ResultReturner.returnData(this, request, new ResultReturner.ResultJsonWriter() {
                @Override
                public void writeJson(JsonWriter out) throws IOException {
                    RequestError error = validateRequest(request);
                    if (error != null) {
                        writeError(out, error.error(), error.description());
                        return;
                    }
                    String mode = request.getStringExtra("mode");
                    String param = request.getStringExtra("param");
                    if ("write".equals(mode)) {
                        try {
                            writeNdefTag(discovery, request.getStringExtra("value"));
                        } catch (IOException | FormatException | IllegalArgumentException | SecurityException e) {
                            writeError(out, "exception", e.getMessage());
                            return;
                        }
                        out.beginObject().name("status").value("ok").endObject();
                    } else if ("read".equals(mode)) {
                        if ("full".equals(param)) {
                            readFullNDEFTag(discovery, out);
                        } else {
                            readNDEFTag(discovery, out);
                        }
                    }
                }
            });
        }

        private static void writeNdefTag(Intent discovery, String value) throws IOException, FormatException {
            if (value == null) throw new IllegalArgumentException("Missing NFC text value");
            Tag tag = discovery.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag.class);
            if (tag == null) throw new IllegalArgumentException("Missing NFC tag");
            Ndef ndef = Ndef.get(tag);
            if (ndef == null) throw new IllegalArgumentException("Tag does not support NDEF");
            if (!ndef.isWritable()) throw new IllegalArgumentException("NFC tag is read-only");
            NdefMessage message = new NdefMessage(NdefRecord.createTextRecord("en", value));
            if (message.getByteArrayLength() > ndef.getMaxSize()) {
                throw new IllegalArgumentException("NFC text exceeds tag capacity");
            }
            try (ndef) {
                ndef.connect();
                ndef.writeNdefMessage(message);
            }
        }

        public void readNDEFTag(Intent intent, JsonWriter out) throws IOException {
            readNdefTag(intent, out, false);
        }

        public void readFullNDEFTag(Intent intent, JsonWriter out) throws IOException {
            readNdefTag(intent, out, true);
        }

        private static void readNdefTag(Intent intent, JsonWriter out, boolean full) throws IOException {
            Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag.class);
            if (tag == null) {
                writeError(out, "Missing Tag", "NFC discovery did not include a tag");
                return;
            }
            Ndef ndef = Ndef.get(tag);
            if (ndef == null) {
                writeError(out, "Wrong Technology", "Termux API supports only NDEF tags");
                return;
            }

            NdefMessage[] messages = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage.class);
            if (messages == null || messages.length == 0) {
                NdefMessage cached = ndef.getCachedNdefMessage();
                messages = cached == null ? new NdefMessage[0] : new NdefMessage[]{cached};
            }

            // Decode before emitting JSON so an invalid record can return one complete error object.
            List<DecodedRecord> records = new ArrayList<>();
            try {
                for (NdefMessage message : messages) {
                    if (message == null) continue;
                    for (NdefRecord record : message.getRecords()) {
                        records.add(new DecodedRecord(record, decodePayload(record)));
                    }
                }
            } catch (IllegalArgumentException e) {
                writeError(out, "Invalid NDEF Record", e.getMessage());
                return;
            }
            if (!full && records.isEmpty()) {
                writeError(out, "Missing NDEF Message", "No NDEF message was found on the tag");
                return;
            }

            out.beginObject();
            if (full) {
                byte[] id = tag.getId();
                out.name("id").value(id == null ? "" : HexFormat.of().formatHex(id));
                out.name("typeTag").value(ndef.getType());
                out.name("maxSize").value(ndef.getMaxSize());
                out.name("techList").beginArray();
                for (String tech : tag.getTechList()) out.value(tech);
                out.endArray();
            }
            if (!records.isEmpty()) {
                out.name(full ? "record" : "Record");
                if (records.size() > 1) out.beginArray();
                for (DecodedRecord decoded : records) {
                    out.beginObject();
                    if (full) {
                        NdefRecord record = decoded.record();
                        out.name("type").value(new String(record.getType(), StandardCharsets.UTF_8));
                        out.name("tnf").value(record.getTnf());
                        Uri uri = record.toUri();
                        if (uri != null) out.name("URI").value(uri.toString());
                        out.name("mime").value(record.toMimeType());
                    }
                    out.name(full ? "payload" : "Payload").value(decoded.payload());
                    out.endObject();
                }
                if (records.size() > 1) out.endArray();
            }
            out.endObject();
        }

        private static String decodePayload(NdefRecord record) {
            byte[] payload = record.getPayload();
            if (payload.length == 0) return "";
            if (record.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(record.getType(), NdefRecord.RTD_TEXT)) {
                int status = payload[0] & 0xff;
                int offset = 1 + (status & 0x3f);
                if (offset > payload.length) throw new IllegalArgumentException("Invalid NDEF text language length");
                return new String(payload, offset, payload.length - offset,
                    (status & 0x80) != 0 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
            }
            return new String(payload, StandardCharsets.UTF_8);
        }

        private static void writeError(JsonWriter out, String error, String description) throws IOException {
            out.beginObject().name("error").value(error).name("description").value(description).endObject();
        }

        private record DecodedRecord(NdefRecord record, String payload) {}

        private record RequestError(String error, String description) {}
    }
}
