package dev.lacia.app.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.lacia.app.LaciaLocale
import dev.lacia.app.HomeActivity
import dev.lacia.core.audio.AdaptiveVad
import dev.lacia.core.wake.HotwordDetector
import dev.lacia.core.wake.PhraseGateHotwordDetector
import dev.lacia.core.wake.TrainedHotwordDetector
import dev.lacia.app.R
import dev.lacia.core.audio.AudioCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Always-on listening, as far as a normal Android app is allowed to do it.
 *
 * The constraint that shapes this file: only the preinstalled assistant may use the system hotword
 * APIs, and those APIs are not in the public SDK anyway. A third-party app therefore keeps the
 * microphone open from a foreground service, which means a permanent notification while it
 * listens. That notification is not decoration — it is the price of the feature, and the onboarding
 * says so before anything starts.
 *
 * What this service does: one microphone tap, fed to [TrainedHotwordDetector]; on a hit it posts a
 * high-priority notification and asks the app to open. The detector runs a small convolutional
 * network over the seconds where somebody is speaking, and nothing at all while the room is quiet.
 */
class WakeWordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var listenJob: Job? = null
    private var detector: HotwordDetector? = null
    private var lastHitAtMs = 0L

    /** Puts the microphone back after a turn that never told us it finished. */
    private val resumeAfterTurn = Runnable { resumeListening() }

    override fun attachBaseContext(newBase: Context) {
        // Notifications and their channels take their strings from this context; see LaciaLocale
        // for the channel-name caveat.
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceRunning = true
        createChannels()

        val settings = WakeWordSettings(this)

        if (!hasMicrophone()) {
            Log.w(TAG, "no microphone permission; stopping")
            notifyProblem(getString(R.string.wake_needs_microphone))
            stopSelf()
            return
        }

        // The foreground-service type arrived in Android 10; before that the two-argument call is
        // the only one, and the microphone needs no declaration.
        startForegroundCompat(listeningNotification(settings.phraseForDisplay()))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startListening(settings: WakeWordSettings) {
        // Replacing the detector matters: the phrase can change while the service is already
        // running, and onCreate does not run again in that case.
        listenJob?.cancel()
        detector?.release()
        detector = null


        val application = applicationContext as? dev.lacia.app.LaciaApplication
        if (application == null) {
            notifyProblem("wake word needs the app process")
            stopSelf()
            return
        }

        detector = if (settings.usesCustomPhrase) {
            PhraseGateHotwordDetector(
                phrases = settings.customPhrases,
                transcriber = application.transcriber,
                vad = AdaptiveVad(),
            )
        } else {
            TrainedHotwordDetector(
                context = this,
                vad = AdaptiveVad(),
                threshold = settings.threshold,
            )
        }

        listenJob = scope.launch {
            val active = detector ?: return@launch

            // A custom phrase is matched by the speech recogniser, and that model is 240 MB.
            // Loading it inside the first detection would swallow the utterance that triggered
            // it, so it is loaded now, while the room is still quiet.
            if (settings.usesCustomPhrase) {
                Log.i(TAG, "loading the speech model for the wake phrase")
                application.transcriber.warmUp()
                Log.i(TAG, "speech model ready; listening for '${settings.phraseForDisplay()}'")
            }

            try {
                active.attach(AudioCapture().blocks()).collect { hit ->
                    val now = System.currentTimeMillis()
                    // A cough can repeat a detection; keep a
                    // floor so a single cough cannot open the app five times.
                    if (now - lastHitAtMs < REFRACTORY_MS) return@collect
                    lastHitAtMs = now
                    onDetected(hit.keyphrase)
                }
            } catch (security: SecurityException) {
                Log.w(TAG, "microphone denied while listening", security)
                notifyProblem(getString(R.string.wake_needs_microphone))
                stopSelf()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Cancelling the job is how the service stops listening; it is not a failure and
                // must not turn into a "wake word failed" notification.
                throw cancelled
            } catch (throwable: Throwable) {
                Log.e(TAG, "wake word failed", throwable)
                notifyProblem(throwable.message ?: "wake word failed")
                stopSelf()
            }
        }
    }

    private fun onDetected(keyphrase: String) {
        Log.i(TAG, "wake word detected: $keyphrase")
        notifyListening(keyphrase)

        // Hand the microphone over before opening the app. This HAL allows one capture at a time:
        // keeping the service listening makes the assistant's own turn fail with
        // "startInput failed: other input already started", so every command after the wake word
        // was lost. The handover runs off the listen job, because it cancels that job.
        scope.launch {
            suspendListening()

            // Opening the app from the background is restricted. Try it, and keep the
            // notification as the fallback so the user is never left with a silent miss.
            val intent = Intent(this@WakeWordService, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(HomeActivity.EXTRA_AUTO_LISTEN, true)
            }
            runCatching { startActivity(intent) }
                .onFailure { Log.w(TAG, "could not open the app; notification only", it) }
        }
    }

    /**
     * Stops the microphone without stopping the service.
     *
     * Called when the assistant takes over the microphone for a turn, and again if the service is
     * asked to pause. The notification stays, because the user needs to know the service is still
     * alive and will start listening again.
     */
    private suspend fun suspendListening() {
        // Waiting for the job matters: the microphone is released in the capture flow's `finally`,
        // and opening the assistant's own capture before that finishes is what this HAL rejects.
        val running = listenJob
        listenJob = null
        running?.cancelAndJoin()
        detector?.release()
        detector = null
        startForegroundCompat(pausedNotification())

        // If the turn never reports back — the activity is killed, or the user leaves it while it
        // is listening — listening restarts anyway rather than staying off until a reboot.
        main.removeCallbacks(resumeAfterTurn)
        main.postDelayed(resumeAfterTurn, SUSPEND_LIMIT_MS)
        Log.i(TAG, "listening paused for a turn")
    }

    /** Takes the microphone back after a turn. Safe to call when already listening. */
    private fun resumeListening() {
        main.removeCallbacks(resumeAfterTurn)
        if (!hasMicrophone()) return
        val settings = WakeWordSettings(this)
        if (listenJob?.isActive == true) return
        startForegroundCompat(listeningNotification(settings.phraseForDisplay()))
        startListening(settings)
        Log.i(TAG, "listening resumed")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Restart if the system kills the process, so "always listening" survives memory pressure.
        if (!hasMicrophone()) return START_STICKY

        when (intent?.action) {
            ACTION_SUSPEND -> scope.launch { suspendListening() }
            ACTION_RESUME -> resumeListening()
            else -> {
                val settings = WakeWordSettings(this)
                // The phrase may have changed since the service started; rebuild the detector and
                // the notification so the screen does not claim a phrase that is no longer being
                // listened for.
                if (listenJob?.isActive != true) {
                    startForegroundCompat(listeningNotification(settings.phraseForDisplay()))
                }
                startListening(settings)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceRunning = false
        main.removeCallbacks(resumeAfterTurn)
        listenJob?.cancel()
        detector?.release()
        detector = null
        scope.cancel()
        super.onDestroy()
    }

    private fun hasMicrophone(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        // Low importance: the listening state must be visible but must not buzz on every change.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LISTENING,
                getString(R.string.wake_channel_listening),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DETECTED,
                getString(R.string.wake_channel_detected),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROBLEM,
                getString(R.string.wake_channel_problem),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private fun pausedNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HomeActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.wake_listening_title))
            .setContentText(getString(R.string.wake_listening_paused))
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun listeningNotification(keyword: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HomeActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_LISTENING)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.wake_listening_title))
            .setContentText(getString(R.string.wake_listening_text, keyword))
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notifyListening(keyword: String) {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, HomeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(HomeActivity.EXTRA_AUTO_LISTEN, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_DETECTED)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.wake_detected_title, keyword))
            .setContentText(getString(R.string.wake_detected_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()

        getSystemService(NotificationManager::class.java)?.notify(DETECTED_ID, notification)
    }

    private fun notifyProblem(message: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_PROBLEM)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(getString(R.string.wake_problem_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()

        getSystemService(NotificationManager::class.java)?.notify(PROBLEM_ID, notification)
    }

    companion object {
        private const val TAG = "Lacia.Wake"
        private const val CHANNEL_LISTENING = "wake_listening"
        private const val CHANNEL_DETECTED = "wake_detected"
        private const val CHANNEL_PROBLEM = "wake_problem"

        private const val NOTIFICATION_ID = 1001
        private const val DETECTED_ID = 1002
        private const val PROBLEM_ID = 1003

        private const val REFRACTORY_MS = 2_000L

        /** How long the microphone may stay handed over before listening is forced back on. */
        private const val SUSPEND_LIMIT_MS = 120_000L

        const val ACTION_SUSPEND = "dev.lacia.app.wake.SUSPEND"
        const val ACTION_RESUME = "dev.lacia.app.wake.RESUME"

        /**
         * True while this process actually runs the service. The engine hands the microphone
         * over around every turn; on a device where the wake word is off, those hand-overs must
         * not start a foreground microphone service from nothing.
         */
        @Volatile
        private var serviceRunning = false

        /** Called when the assistant starts a turn; frees the microphone for it. */
        fun suspend(context: Context) {
            if (!serviceRunning) return
            context.startService(
                Intent(context, WakeWordService::class.java).setAction(ACTION_SUSPEND),
            )
        }

        /** Called when a turn is over; the wake word becomes available again. */
        fun resume(context: Context) {
            if (!serviceRunning) return
            context.startService(
                Intent(context, WakeWordService::class.java).setAction(ACTION_RESUME),
            )
        }

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }
    }
}
