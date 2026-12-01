package dev.lacia.app.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.util.Log
import androidx.core.content.ContextCompat
import dev.lacia.app.LaciaApplication
import dev.lacia.core.common.PipelineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * The default-assistant entry point: a session is shown, one turn runs, the session finishes.
 *
 * Two things to watch when this starts misbehaving on a real device:
 *
 * 1. **Microphone access from a session.** Sessions run with the assistant role, and normally
 *    the runtime `RECORD_AUDIO` grant the user gave the app applies. If you see `AudioRecord`
 *    failing to initialise, check the grant before blaming the audio code.
 * 2. **One turn per show.** Running a turn in `onCreate` rather than [onShow] produces
 *    "nothing happens after the first time you long-press home", because the system reuses
 *    sessions more than you would expect.
 */
class LaciaSession(sessionContext: Context) : VoiceInteractionSession(sessionContext) {

    private val appContext = sessionContext.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var turnJob: Job? = null

    @SuppressLint("MissingPermission") // RECORD_AUDIO is granted at runtime and checked below.
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)

        val application = appContext as? LaciaApplication
        if (application == null) {
            Log.e(TAG, "session has no LaciaApplication; finishing")
            finish()
            return
        }

        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            Log.w(TAG, "RECORD_AUDIO not granted; open the app once to grant it")
            finish()
            return
        }

        turnJob?.cancel()
        turnJob = scope.launch {
            try {
                converse(application)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                Log.e(TAG, "turn failed", throwable)
            } finally {
                finish()
            }
        }
    }

    /**
     * A session is a conversation, not a single command.
     *
     * The first turn waits for speech indefinitely. After that, the microphone stays open for a
     * follow-up window: long when the assistant just asked something (the user is thinking), short
     * after a plain reply. If nobody speaks, the session closes instead of holding the microphone
     * for the next hour, and the wake word is needed again.
     */
    private suspend fun converse(application: LaciaApplication) {
        // One capture at a time, on this phone's HAL: the wake service and this session both
        // open one, and "other input already started" was how every command was lost. These two
        // calls tell the detector to hand the microphone over for the whole conversation —
        // sessions now run booking-length, well past the wake service's own two-minute
        // resume-limits — and to take it back when the conversation ends. Best effort, and only
        // when the wake service is enabled: starting it just to pause it would leave a silent
        // foreground notification behind.
        if (dev.lacia.app.wake.WakeWordSettings(application).enabled) {
            runCatching { dev.lacia.app.wake.WakeWordService.suspend(application) }
        }
        try {
            converseInner(application)
        } finally {
            if (dev.lacia.app.wake.WakeWordSettings(application).enabled) {
                runCatching { dev.lacia.app.wake.WakeWordService.resume(application) }
            }
        }
    }

    private suspend fun converseInner(application: LaciaApplication) {
        var turns = 0
        var asked = false

        while (true) {
            var question = false
            var completed = false
            val window = when {
                turns == 0 -> null
                asked -> ANSWER_WINDOW_MS
                else -> FOLLOW_UP_WINDOW_MS
            }

            application.engine.listenOnce(window).collect { event ->
                Log.i(TAG, describe(event))
                when (event) {
                    is PipelineEvent.TurnFinished -> {
                        question = event.awaitingAnswer
                        completed = true
                    }

                    PipelineEvent.FollowUpExpired -> completed = false
                    else -> Unit
                }
            }

            turns++
            if (!completed || turns >= MAX_TURNS) return
            asked = question
        }
    }

    override fun onHide() {
        turnJob?.cancel()
        turnJob = null
        super.onHide()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun describe(event: PipelineEvent): String = when (event) {
        PipelineEvent.HotwordDetected -> "listening"
        is PipelineEvent.Partial -> "partial: ${event.text}"
        is PipelineEvent.Utterance -> "heard: ${event.text}"
        is PipelineEvent.Reply -> "reply: ${event.text}"
        is PipelineEvent.Failed -> "failed: ${event.reason}"
        is PipelineEvent.TurnFinished -> event.summary
        PipelineEvent.FollowUpExpired -> "no follow-up; closing"
    }

    private companion object {
        const val TAG = "Lacia.Session"

        /** How long the microphone stays open after a plain reply. */
        const val FOLLOW_UP_WINDOW_MS = 6_000L

        /** How long it waits for the answer to a question it just asked. */
        const val ANSWER_WINDOW_MS = 20_000L

        /**
         * A runaway conversation should end, not hold the microphone. The cap has to be counted
         * in exchanges, though, not in commands: an assistant that works through a booking —
         * filter, question, answer, next options, book, confirm — spends a dozen short turns in
         * one session, and a cap below that ends the exchange mid-job.
         */
        const val MAX_TURNS = 20
    }
}
