package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.telephony.SubscriptionManager;
import android.telephony.SmsManager;

import com.termux.api.TermuxApiReceiver;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class SmsSendApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void clearResults() {
        CapturingResultReturner.reset();
    }

    @Test
    public void smsSendWritesExplicitErrorsOnMissingRecipientsOrUnknownSimSlot() {
        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        shadowOf(sm).setActiveSubscriptionInfoList(Collections.emptyList());
        record Rejected(Intent request, String error) {}
        for (Rejected rejected : List.of(new Rejected(new Intent(), "No recipient"),
                new Rejected(new Intent().putExtra("recipients", new String[0]), "No recipient"),
                new Rejected(new Intent().putExtra("recipients", new String[]{"+15551234"})
                    .putExtra("slot", 9), "Sim slot 9 not found"))) {
            String output = send(app, rejected.request(), "hello");
            assertTrue(output, output.contains(rejected.error()));
        }
    }

    @Test
    public void smsSendRejectsEmptyBodyAndEntireBatchWithBlankRecipient() {
        var manager = shadowOf(app.getSystemService(SmsManager.class));
        assertTrue(send(app, new Intent().putExtra("recipients", new String[]{"+15551234"}), "")
            .contains("message must not be empty"));
        for (String invalid : new String[]{null, " \t "}) {
            assertTrue(send(app, new Intent().putExtra("recipients", new String[]{"+15551234", invalid}), "hello")
                .contains("Recipient must not be blank"));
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
        var request = new Intent().putExtra("recipients", new String[]{"+15551234"}).putExtra("slot", 1);
        assertEquals("", send(app, request, "hello"));
        var sent = shadowOf(subscription).getLastSentMultipartTextMessageParams();
        assertNotNull(sent);
        assertEquals("+15551234", sent.getDestinationAddress());
        assertEquals(List.of("hello"), sent.getParts());

        Context noSms = HardwareApiResult.withoutService(app, app.getSystemServiceName(SmsManager.class));
        assertTrue(send(noSms, request, "hello").contains("SmsManager not supported"));
    }

    private static String send(Context context, Intent request, String stdin) {
        CapturingResultReturner.reset();
        CapturingResultReturner.stdin = stdin;
        SmsSendAPI.onReceive(new TermuxApiReceiver(), context, request);
        return CapturingResultReturner.singleOutput();
    }
}
