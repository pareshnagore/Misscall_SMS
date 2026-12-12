package com.pareshnagore.misscallsms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the sent / delivery receipts attached to every outgoing reply and writes
 * the outcome onto that reply's log row, so the app can show "sent", "delivered" or
 * the reason it failed instead of assuming success.
 *
 * Reached only through the PendingIntents created in SmsReplier (explicit intents to
 * this exact receiver), never from another app.
 */
class SmsStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val number = intent.getStringExtra(SmsReplier.EXTRA_NUMBER) ?: return
        val timestamp = intent.getLongExtra(SmsReplier.EXTRA_TIMESTAMP, -1L)
        if (timestamp < 0L) return

        when (intent.action) {
            SmsReplier.ACTION_SMS_SENT -> {
                if (resultCode == Activity.RESULT_OK) {
                    SmsReplier.updateStatus(context, number, timestamp, "sent", null)
                } else {
                    SmsReplier.updateStatus(
                        context,
                        number,
                        timestamp,
                        "failed",
                        SmsReplier.describeResult(resultCode)
                    )
                }
            }

            SmsReplier.ACTION_SMS_DELIVERED -> {
                if (resultCode == Activity.RESULT_OK) {
                    SmsReplier.updateStatus(context, number, timestamp, "delivered", null)
                } else {
                    SmsReplier.updateStatus(
                        context,
                        number,
                        timestamp,
                        "failed",
                        "not delivered: " + SmsReplier.describeResult(resultCode)
                    )
                }
            }
        }
    }
}
