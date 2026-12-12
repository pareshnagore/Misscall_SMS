package com.pareshnagore.misscallsms

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/**
 * Turns the phone-state broadcast stream into "this ring ended without being
 * answered", then hands the work to SmsReplier.
 *
 * Two things keep this reliable without a foreground service (and so without a
 * permanent notification):
 *   - goAsync() keeps the process alive while the call log settles and the SMS is
 *     handed to the radio, instead of a postDelayed() that dies with the process;
 *   - a one-shot JobScheduler job 15s later re-does the same work if the process was
 *     killed anyway. The duplicate is harmless: SmsReplier skips calls it has
 *     already handled.
 */
class MissedCallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                // The caller number is available here because the app holds
                // READ_CALL_LOG; it is not available to apps without it.
                val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                prefs.edit()
                    .putString(KEY_NUMBER, number ?: "")
                    .putLong(KEY_RING_TIME, System.currentTimeMillis())
                    .putBoolean(KEY_ANSWERED, false)
                    .apply()
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                // Picked up (or an outgoing call started): not a missed call.
                prefs.edit().putBoolean(KEY_ANSWERED, true).apply()
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                val ringTime = prefs.getLong(KEY_RING_TIME, 0L)
                val answered = prefs.getBoolean(KEY_ANSWERED, false)
                val number = prefs.getString(KEY_NUMBER, "") ?: ""
                if (ringTime <= 0L) return
                if (answered) {
                    prefs.edit().putLong(KEY_RING_TIME, 0L).apply()
                    return
                }
                reply(context, number, ringTime)
            }
        }
    }

    private fun reply(context: Context, number: String, ringTime: Long) {
        val pending = goAsync()
        Thread {
            try {
                SmsReplier.replyToMissedCalls(context, number, ringTime)
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
        scheduleFallback(context)
    }

    private fun scheduleFallback(context: Context) {
        try {
            val job = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, MissedCallJobService::class.java)
            )
                .setMinimumLatency(15_000L)
                .setOverrideDeadline(30_000L)
                .build()
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler)
                .schedule(job)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val PREFS = "missed_call_ring"
        const val KEY_NUMBER = "ring_number"
        const val KEY_RING_TIME = "ring_time"
        const val KEY_ANSWERED = "answered"
        private const val JOB_ID = 4711
    }
}
