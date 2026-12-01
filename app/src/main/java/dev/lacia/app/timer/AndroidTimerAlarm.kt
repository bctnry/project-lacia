package dev.lacia.app.timer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.lacia.skills.TimerAlarm

/**
 * The countdown, held by AlarmManager instead of by a coroutine.
 *
 * The coroutine version died with the process: force-stop, a crash, or the system reclaiming the
 * app left the user with a promise and silence. An alarm survives all three, wakes the device from
 * doze, and delivers to [TimerReceiver] even when the app was never running.
 *
 * Exact alarms need `SCHEDULE_EXACT_ALARM` and, on Android 12+, the user's permission. If it is
 * missing the alarm is still scheduled with `setAndAllowWhileIdle`, which can be delayed by the
 * system — late is better than never, and the log says which one happened.
 */
class AndroidTimerAlarm(private val context: Context) : TimerAlarm {

    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    override fun schedule(durationMs: Long, announcement: String) {
        val triggerAt = System.currentTimeMillis() + durationMs
        val intent = Intent(context, TimerReceiver::class.java)
            .putExtra(TimerReceiver.EXTRA_ANNOUNCEMENT, announcement)
            .putExtra(TimerReceiver.EXTRA_TRIGGER_AT, triggerAt)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        Log.i(TAG, "scheduled ${if (exact) "exact" else "inexact"} alarm for +$durationMs ms")
        if (exact) {
            // setAlarmClock rather than setExactAndAllowWhileIdle: allow-while-idle alarms are
            // rate-limited by the platform (roughly one a minute, longer in doze), which is the
            // wrong failure mode for a countdown. Alarm-clock alarms are exempt from that
            // throttling and are what timer apps are expected to use.
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAt, showIntent()),
                pending,
            )
        } else {
            Log.w(TAG, "exact alarms not permitted; the timer may fire late")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
    }

    /** Tapping the status-bar alarm opens the app instead of an irrelevant screen. */
    private fun showIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, dev.lacia.app.MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    override fun cancel() {
        val intent = Intent(context, TimerReceiver::class.java)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.cancel(pending)
        pending.cancel()
    }

    private companion object {
        const val TAG = "Lacia.Timer"

        /** One countdown at a time; a second one replaces the first. */
        const val REQUEST_CODE = 4101
    }
}
