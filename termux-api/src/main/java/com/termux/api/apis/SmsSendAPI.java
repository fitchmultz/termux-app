package com.termux.api.apis;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;
import android.telephony.SubscriptionInfo;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;

public class SmsSendAPI {

    private static final String LOG_TAG = "SmsSendAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.WithStringInput() {
            @RequiresPermission(allOf = { Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS })
            @Override
            public void writeResult(PrintWriter out) {
                String[] recipients = intent.getStringArrayExtra("recipients");

                if (recipients == null || recipients.length == 0) {
                    Logger.logError(LOG_TAG, "No recipient given");
                    out.println("No recipient given");
                    return;
                }
                for (String recipient : recipients) {
                    if (recipient == null || recipient.isBlank()) {
                        out.println("Recipient must not be blank");
                        return;
                    }
                }
                if (inputString == null || inputString.isEmpty()) {
                    out.println("SMS message must not be empty");
                    return;
                }

                final SmsManager smsManager = getSmsManager(context, intent, out);
                if (smsManager == null) return;

                final ArrayList<String> messages = smsManager.divideMessage(inputString);
                for (String recipient : recipients) {
                    smsManager.sendMultipartTextMessage(recipient, null, messages, null, null);
                }
            }
        });
    }

    @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
    static SmsManager getSmsManager(Context context, final Intent intent) {
        return getSmsManager(context, intent, null);
    }

    @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
    static SmsManager getSmsManager(Context context, final Intent intent, @Nullable PrintWriter out) {
        SmsManager smsManager = context.getSystemService(SmsManager.class);
        if (smsManager == null) {
            String error = "SmsManager not supported";
            Logger.logError(LOG_TAG, error);
            if (out != null) out.println(error);
            return null;
        }
        int slot = intent.getIntExtra("slot", -1);
        if (slot == -1) {
            return smsManager;
        } else {
            SubscriptionManager sm = context.getSystemService(SubscriptionManager.class);
            if (sm == null) {
                String error = "SubscriptionManager not supported";
                Logger.logError(LOG_TAG, error);
                if (out != null) out.println(error);
                return null;
            }
            List<SubscriptionInfo> activeSubs = sm.getActiveSubscriptionInfoList();
            if (activeSubs != null) {
                for (SubscriptionInfo si : activeSubs) {
                    if (si.getSimSlotIndex() == slot) {
                        return smsManager.createForSubscriptionId(si.getSubscriptionId());
                    }
                }
            }
            String error = "Sim slot " + slot + " not found";
            Logger.logError(LOG_TAG, error);
            if (out != null) out.println(error);
            return null;
        }
    }

}
