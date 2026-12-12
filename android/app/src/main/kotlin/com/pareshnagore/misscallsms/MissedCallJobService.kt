package com.pareshnagore.misscallsms

import android.app.job.JobParameters
import android.app.job.JobService

/**
 * Safety net for a missed call whose reply never got sent because Android killed the
 * app while the broadcast receiver was finishing. The system re-runs this job even if
 * our process is gone; SmsReplier skips anything already handled, so a reply that did
 * go out is never repeated.
 */
class MissedCallJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        val prefs = getSharedPreferences(MissedCallReceiver.PREFS, MODE_PRIVATE)
        val ringTime = prefs.getLong(MissedCallReceiver.KEY_RING_TIME, 0L)
        val number = prefs.getString(MissedCallReceiver.KEY_NUMBER, "") ?: ""
        if (ringTime <= 0L) return false

        Thread {
            try {
                SmsReplier.replyToMissedCalls(this, number, ringTime)
            } catch (_: Exception) {
            } finally {
                // Clear only if no newer ring has overwritten the slot meanwhile.
                if (prefs.getLong(MissedCallReceiver.KEY_RING_TIME, 0L) == ringTime) {
                    prefs.edit().putLong(MissedCallReceiver.KEY_RING_TIME, 0L).apply()
                }
                jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
