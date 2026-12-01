package dev.lacia.core.common

import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Wall-clock measurement of one voice turn, from wake trigger to first audio out.
 *
 * One [TurnTrace] is created when a turn starts and handed down through VAD, ASR, routing and
 * TTS. Every stage records when it finished with [mark], or how long a block took with [span].
 * [flush] writes a single line to logcat and returns the same string so the debug screen can
 * show it without scraping logcat.
 *
 * Latency tuning is impossible without these numbers, so nothing in the pipeline is allowed to
 * finish silently.
 *
 * Budgets in [LatencyBudget] are **deltas between consecutive marks**, not absolute time since
 * the turn started. A turn where the user waits two seconds before speaking is not a regression.
 */
class TurnTrace(val id: Long = nextId()) {

    data class Mark(val name: String, val atMs: Long, val durationMs: Long? = null)

    private val originNanos = System.nanoTime()
    private val marks = CopyOnWriteArrayList<Mark>()
    private val budgetWarnings = CopyOnWriteArrayList<String>()

    fun elapsedMs(): Long = (System.nanoTime() - originNanos) / 1_000_000

    /** Records that [name] finished now. Returns milliseconds since the turn started. */
    fun mark(name: String): Long {
        val at = elapsedMs()
        val previous = marks.lastOrNull()?.atMs ?: 0L
        marks += Mark(name, at)

        val budget = LatencyBudget.targetsMs[name]
        if (budget != null) {
            // Every budget except the whole-turn one is measured as a delta between marks, so a
            // user who pauses before speaking does not look like a pipeline regression.
            val measured = if (name == "turn") at else at - previous
            if (measured > budget) {
                budgetWarnings += "$name took ${measured}ms (budget ${budget}ms)"
            }
        }
        return at
    }

    /** Measures a block of work and records it under [name]. */
    fun <T> span(name: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            marks += Mark(name, elapsedMs(), (System.nanoTime() - started) / 1_000_000)
        }
    }

    fun summary(): String {
        val body = marks.joinToString(" ") { mark ->
            if (mark.durationMs == null) {
                "${mark.name}@${mark.atMs}"
            } else {
                "${mark.name}@${mark.atMs}(${mark.durationMs}ms)"
            }
        }
        val verdict = if (budgetWarnings.isEmpty()) "ok" else budgetWarnings.joinToString("; ")
        return "turn#$id | $body || $verdict"
    }

    fun flush(): String {
        mark("turn")
        val line = summary()
        Log.i(TAG, line)
        return line
    }

    companion object {
        const val TAG = "Lacia.Latency"

        private val counter = AtomicLong()

        fun nextId(): Long = counter.incrementAndGet()
    }
}

/**
 * Per-stage latency targets. These are the numbers that decide whether the assistant feels
 * like Siri or like a 2010 call centre, so treat an exceeded budget as a bug, not a warning.
 */
object LatencyBudget {
    const val TURN_TOTAL_MS = 2_500L

    val targetsMs: Map<String, Long> = mapOf(
        // wake -> user starts talking. Mostly a user-behaviour number, useful for context only.
        "speech_start" to 1_500L,
        // speech_start -> VAD decides the user stopped. This is the silence tail we pay for.
        "endpoint" to 1_200L,
        // endpoint -> final transcript.
        "asr_final" to 300L,
        // asr_final -> a decision exists. Generous, because one LLM round trip is allowed here.
        "route" to 800L,
        // route -> we hand text to TTS.
        "tts_start" to 150L,
        // whole turn.
        "turn" to TURN_TOTAL_MS,
    )
}
