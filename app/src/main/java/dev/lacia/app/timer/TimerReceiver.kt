package dev.lacia.app.timer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.lacia.app.LaciaLocale
import dev.lacia.app.MainActivity
import dev.lacia.app.R
import dev.lacia.core.tts.PlatformSynthesizer
import dev.lacia.core.tts.ScriptSynthesizer
import dev.lacia.core.tts.SherpaSynthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The moment a countdown ends.
 *
 * Two things happen, in order of reliability: a notification is posted, and the announcement is
 * spoken. The notification does not depend on the app process, the speech engine, or the
 * notification permission being granted for speech to work — if the engine is missing, the user
 * still sees the timer, which is the difference between a late timer and a lost one.
 *
 * `goAsync` gives the receiver a few seconds of life for the speech attempt; the speech engine
 * itself takes about two seconds to bind on a cold start.
 */
class TimerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val announcement = intent.getStringExtra(EXTRA_ANNOUNCEMENT) ?: "Timer finished."
        val triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L)
        if (triggerAt > 0L) {
            Log.i(TAG, "fired ${System.currentTimeMillis() - triggerAt} ms after the requested time")
        }
        postNotification(context, announcement)

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            // Reuse the application's synthesizer when this process already has one; a second
            // instance would load the Mandarin model again, which costs seconds the timer does
            // not have.
            val application = context.applicationContext as? dev.lacia.app.LaciaApplication
            val synthesizer = application?.synthesizer
                ?: ScriptSynthesizer(PlatformSynthesizer(context), SherpaSynthesizer(context))
            try {
                withTimeoutOrNull(SPEAK_TIMEOUT_MS) { synthesizer.speak(announcement) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                Log.w(TAG, "timer announcement could not be spoken", throwable)
            } finally {
                synthesizer.release()
                pending.finish()
            }
        }
    }

    private fun postNotification(context: Context, announcement: String) {
        // The channel name is user-visible in the system notification settings, so resolve it
        // under the chosen UI language like the activities do. Re-creating an existing channel
        // is deliberately not guarded: since Android 9 the platform applies name changes, which
        // is what lets this channel follow the UI language too (API 27 ignores renames).
        val localized = LaciaLocale.wrap(context)
        val manager = localized.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                localized.getString(R.string.timer_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )

        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(announcement)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "timer notification not shown", it) }
    }

    companion object {
        const val EXTRA_ANNOUNCEMENT = "announcement"
        const val EXTRA_TRIGGER_AT = "trigger_at"

        private const val TAG = "Lacia.Timer"
        private const val CHANNEL = "timers"
        private const val NOTIFICATION_ID = 4201
        private const val SPEAK_TIMEOUT_MS = 15_000L
    }
}
