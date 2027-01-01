package dev.lacia.app.debug

import android.util.Log
import dev.lacia.app.LaciaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * The `files/prompt.txt` hook, and the only part of the old debug screen that outlived it.
 *
 * `scripts/agent-suite.sh` (and the phone-use benchmark it implements) hands a goal to the app
 * by copying a text file into the app's private storage — the one channel adb can write to in a
 * debug build and the app can read without a microphone or a spoken turn — then waits for the
 * answer in logcat under the [TAG] tag. The screen that used to watch for that file was deleted;
 * this watcher keeps the contract alive without a UI, at application scope so it does not matter
 * which activity the harness leaves on screen.
 *
 * It is compiled into debug builds only ([LaciaApplication] checks `BuildConfig.DEBUG`): a
 * release build must not execute a command placed in its own storage.
 *
 * The two strings below are read by the scripts, not by people: `llm outcome:` is the success
 * marker `scripts/agent-suite.sh` waits for, and the outcome text has to keep the router's own
 * rendering — a `Confirm(...)` prompt is how the suite tells "asked before deleting" from
 * "deleted without asking".
 */
object BenchPrompt {

    /** Logcat tag the suite filters on (`adb logcat -s Lacia.Sample`). */
    const val TAG = "Lacia.Sample"

    private const val PROMPT = "prompt.txt"
    /** Answers to a question the loop asked: delivered without clearing the pending ask. */
    private const val ANSWER = "answer.txt"
    private const val POLL_MS = 1_500L

    /**
     * A goal older than this belongs to an episode that died before consuming it. Executing it
     * on the next launch would run a stale task while the harness waits for the new one, and
     * would then delete the evidence. A genuine redelivery writes the file seconds before the
     * relaunch, so age separates the two cleanly.
     */
    private const val STALE_MS = 90_000L

    fun start(app: LaciaApplication, scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            var warmed = false
            fun take(name: String, label: String): String? {
                val file = File(app.filesDir, name)
                if (!file.exists()) return null
                val age = System.currentTimeMillis() - file.lastModified()
                if (age > STALE_MS) {
                    Log.w(TAG, "discarding stale $label from ${age / 1000}s ago")
                    file.delete()
                    return null
                }
                // Read and delete before asking: a turn can be slow, and a second launch while
                // it runs must not replay the same input.
                val prompt = runCatching { file.readText().trim() }.getOrNull().orEmpty()
                file.delete()
                return prompt.takeIf { it.isNotEmpty() }
            }
            while (true) {
                val question = take(ANSWER, "answer.txt")
                if (question != null) {
                    ask(app, question, fresh = false, warm = false)
                }
                val prompt = take(PROMPT, "prompt.txt")
                if (prompt != null) {
                    if (!warmed) {
                        // 182 MB of encoder: paying that inside the measured turn
                        // reads as a slow model instead of a cold start.
                        warmed = true
                        runCatching { app.engine.warmUp() }
                    }
                    ask(app, prompt, fresh = true, warm = false)
                }
                delay(POLL_MS)
            }
        }
    }

    private suspend fun ask(app: LaciaApplication, prompt: String, fresh: Boolean, warm: Boolean) {
        // A stale ask from an episode that died mid-question would consume this goal as its
        // answer ("asked: Let me control the phone to…" replies). Every fresh harness goal
        // resets pending state; an answer.txt reply must keep the pending question so
        // Conversation routes the text to its onAnswer continuation.
        if (fresh) app.engine.resetPendingState()
        Log.i(TAG, "input path=${if (fresh) "prompt" else "answer"} chars=${prompt.length}")
        var outcome = runCatching { app.engine.ask(prompt) }.getOrElse { throwable ->
            Log.e(TAG, "llm path failed", throwable)
            return
        }
        // The app's own phone-control confirmation ("Let me control the phone to…") is a
        // live-mode gate the bench user can never answer; one episode dies on it otherwise.
        // The harness user confirms every such gate once.
        if (app.engine.awaitingConfirmation) {
            outcome = runCatching { app.engine.ask("yes") }.getOrElse { outcome }
        }
        Log.i(TAG, "llm outcome: $outcome")
    }
}
