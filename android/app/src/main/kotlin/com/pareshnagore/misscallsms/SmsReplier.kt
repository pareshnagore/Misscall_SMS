package com.pareshnagore.misscallsms

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sends the auto-reply and records an honest status for every attempt:
 *
 *   pending  -> the message was handed to SmsManager, no receipt yet
 *   sent     -> the network accepted it (sent receipt RESULT_OK)
 *   delivered-> the receiving handset acknowledged it (delivery receipt RESULT_OK)
 *   failed   -> a receipt reported an error, or sending threw; "reason" says why
 *   skipped  -> deliberately not replied to (the number is a saved contact)
 *
 * Every message carries real sent and delivery PendingIntents, which is what the
 * previous single sendTextMessage(..., null, null) call was missing.
 */
object SmsReplier {

    const val ACTION_SMS_SENT = "misscall_sms.action.SMS_SENT"
    const val ACTION_SMS_DELIVERED = "misscall_sms.action.SMS_DELIVERED"

    const val EXTRA_NUMBER = "reply_number"
    const val EXTRA_TIMESTAMP = "reply_timestamp"
    const val EXTRA_PART = "reply_part"

    private const val PREFS = "missed_call_sms"
    private const val KEY_LOG = "sms_sent_log"
    private const val KEY_HANDLED = "handled_missed_calls"
    private const val MAX_HANDLED = 300
    private const val FALLBACK_TEXT = "I missed your call, will get back soon."

    // The call log row for a call is written a moment after the call ends, so give
    // the platform a few seconds before reading it. We are on a background thread
    // held alive by goAsync()/JobService, so this costs nothing else.
    private const val CALL_LOG_SETTLE_MS = 3000L
    private const val LOOKBACK_MS = 60_000L

    private val lock = Any()

    /** Replies to every missed call that the ring which just finished produced. */
    fun replyToMissedCalls(context: Context, ringNumber: String?, ringTime: Long) {
        try {
            Thread.sleep(CALL_LOG_SETTLE_MS)
        } catch (_: InterruptedException) {
        }
        for (candidate in missedCallCandidates(context, ringNumber, ringTime)) {
            attempt(context, candidate.first, candidate.second)
        }
    }

    /**
     * Finds the missed call-log rows for this ring. Falls back to the number carried
     * by the PHONE_STATE broadcast when no row has been written yet.
     */
    private fun missedCallCandidates(
        context: Context,
        ringNumber: String?,
        ringTime: Long
    ): List<Pair<String, Long>> {
        val found = mutableListOf<Pair<String, Long>>()
        if (ringTime > 0L) {
            try {
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                    "${CallLog.Calls.DATE} >= ?",
                    arrayOf((ringTime - LOOKBACK_MS).toString()),
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.getInt(2) != CallLog.Calls.MISSED_TYPE) continue
                        val number = cursor.getString(0) ?: continue
                        if (number.isBlank()) continue
                        found.add(Pair(number, cursor.getLong(1)))
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (found.isEmpty() && !ringNumber.isNullOrBlank() && ringTime > 0L) {
            found.add(Pair(ringNumber, ringTime))
        }
        return found
    }

    /** Replies to one missed call unless it was already handled. */
    fun attempt(context: Context, number: String, timestamp: Long) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val handled = JSONArray(prefs.getString(KEY_HANDLED, "[]"))
            if (isHandled(handled, number, timestamp)) return

            // Mark before sending: a duplicate text to a stranger is worse than none.
            markHandled(prefs, handled, number, timestamp)

            if (!isUnknownNumber(context, number)) {
                writeLog(context, number, timestamp, "skipped", "saved contact")
                return
            }

            val text = readTemplate(context)
            if (text.isBlank()) {
                writeLog(context, number, timestamp, "failed", "no message text saved")
                return
            }

            writeLog(context, number, timestamp, "pending", null)
            try {
                send(context, number, timestamp, text)
            } catch (e: Exception) {
                updateStatus(
                    context,
                    number,
                    timestamp,
                    "failed",
                    e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    private fun send(context: Context, number: String, timestamp: Long, text: String) {
        val sms = SmsManager.getDefault()
        val parts = sms.divideMessage(text)
        val sent = ArrayList<PendingIntent>(parts.size)
        val delivered = ArrayList<PendingIntent>(parts.size)
        for (i in parts.indices) {
            sent.add(statusIntent(context, ACTION_SMS_SENT, number, timestamp, i))
            delivered.add(statusIntent(context, ACTION_SMS_DELIVERED, number, timestamp, i))
        }
        if (parts.size > 1) {
            sms.sendMultipartTextMessage(number, null, parts, sent, delivered)
        } else {
            sms.sendTextMessage(number, null, text, sent[0], delivered[0])
        }
    }

    private fun statusIntent(
        context: Context,
        action: String,
        number: String,
        timestamp: Long,
        part: Int
    ): PendingIntent {
        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_NUMBER, number)
            putExtra(EXTRA_TIMESTAMP, timestamp)
            putExtra(EXTRA_PART, part)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val requestCode = ("$action|$number|$timestamp|$part").hashCode()
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    /** Records a status for the row identified by (number, missed-call timestamp). */
    fun updateStatus(
        context: Context,
        number: String,
        timestamp: Long,
        status: String,
        reason: String?
    ) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val log = JSONArray(prefs.getString(KEY_LOG, "[]"))
            for (i in 0 until log.length()) {
                val row = log.getJSONObject(i)
                if (row.optString("number") != number) continue
                if (row.optLong("timestamp") != timestamp) continue

                val current = row.optString("status")
                // Never walk back the best news we already have.
                if (current == "delivered") return
                if (current == status) return
                if (current == "failed" && status == "sent") return
                if (current == "skipped") return

                row.put("status", status)
                if (status == "delivered") {
                    row.put("delivered_time", System.currentTimeMillis())
                }
                if (reason == null) row.remove("reason") else row.put("reason", reason)
                prefs.edit().putString(KEY_LOG, log.toString()).apply()
                return
            }
        }
    }

    /** Plain-English reason for a SmsManager result code. */
    fun describeResult(resultCode: Int): String = when (resultCode) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "carrier rejected the message"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "no network service"
        SmsManager.RESULT_ERROR_NULL_PDU -> "invalid message data"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "radio off / airplane mode"
        else -> "error code $resultCode"
    }

    private fun markHandled(
        prefs: SharedPreferences,
        handled: JSONArray,
        number: String,
        timestamp: Long
    ) {
        val entry = JSONObject()
        entry.put("number", number)
        entry.put("timestamp", timestamp)
        handled.put(entry)

        // Only the newest entries can ever matter: a reply is triggered only for the
        // call that just ended, never for an old one.
        val trimmed = JSONArray()
        val firstKept = maxOf(0, handled.length() - MAX_HANDLED)
        for (i in firstKept until handled.length()) trimmed.put(handled.get(i))
        prefs.edit().putString(KEY_HANDLED, trimmed.toString()).apply()
    }

    private fun isHandled(handled: JSONArray, number: String, timestamp: Long): Boolean {
        for (i in 0 until handled.length()) {
            val entry = handled.getJSONObject(i)
            if (entry.optString("number") == number && entry.optLong("timestamp") == timestamp) {
                return true
            }
        }
        return false
    }

    private fun writeLog(
        context: Context,
        number: String,
        timestamp: Long,
        status: String,
        reason: String?
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val log = JSONArray(prefs.getString(KEY_LOG, "[]"))
        val row = JSONObject()
        row.put("number", number)
        row.put("timestamp", timestamp)
        row.put("status", status)
        row.put("sent_time", System.currentTimeMillis())
        if (reason != null) row.put("reason", reason)
        log.put(row)
        prefs.edit().putString(KEY_LOG, log.toString()).apply()
    }

    /** The message template the user saved in the app (Flutter's SharedPreferences). */
    private fun readTemplate(context: Context): String {
        val flutterPrefs =
            context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val saved = flutterPrefs.getString("flutter.sms_text", null)
        return if (saved.isNullOrBlank()) FALLBACK_TEXT else saved
    }

    /** True when the number is NOT in the user's contacts. */
    private fun isUnknownNumber(context: Context, number: String): Boolean {
        val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
            .appendPath(number)
            .build()
        var known = false
        try {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup._ID),
                null,
                null,
                null
            )?.use { cursor ->
                known = cursor.moveToFirst()
            }
        } catch (_: Exception) {
            return true
        }
        return !known
    }
}
