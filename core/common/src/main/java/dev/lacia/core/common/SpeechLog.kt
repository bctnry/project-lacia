package dev.lacia.core.common

import java.util.concurrent.atomic.AtomicLong

/**
 * The record of everything the assistant said, and everything it decided to say.
 *
 * Responsiveness used to be unobservable: milestone lines ran inside `ctx.speak`, the benchmark
 * emulator had no audio sink, and no log captured them — so no verdict and no debug session
 * could tell whether a single spoken line was ever uttered. Every speech path now funnels
 * through [dev.lacia.core.tts.RecordedSynthesizer] (what was actually played, with its
 * duration) and this log; terminal episode reports land as unspoken `outcome` lines, so the
 * artifact shows what the agent decided as well as what it voiced.
 *
 * Scope of the record: what the assistant said and when. The artifact deliberately does NOT
 * grade it — benchmark verdicts stay app-state based, and this file exists for humans, the
 * response harness, and post-run review over any emulator or device, audio sink or no.
 *
 * Fields: [Line.turn] identifies the voice turn or benchmark request that produced the line;
 * [Line.episode] identifies the phone-control episode. The sink decides persistence; the
 * [FileSpeechLogSink-like] app sink rotates files per episode so a session's recording can be
 * pulled as one artifact.
 */
object SpeechLog {

    /** One utterance, spoken or only decided. */
    data class Line(
        /** Monotonic per-process sequence: line N+1 happened after line N. */
        val seq: Long,
        /** Wall-clock epoch millis when the utterance finished being produced. */
        val atWallClockMs: Long,
        /** Milliseconds the speaking took; 0 for unspoken lines. */
        val durationMs: Long,
        /** False for terminal reports that were recorded rather than voiced. */
        val spoken: Boolean,
        /** Which layer spoke: "synth", or "outcome" for the episode's terminal report. */
        val by: String,
        /** The turn's identifier — "voice-*" for sessions, "bench-*" for benchmark requests. */
        val turn: String?,
        /** The running phone-control episode's tag, if an episode is open. */
        val episode: String?,
        val text: String,
    )

    fun interface Sink {
        fun record(line: Line)
    }

    /** Where lines go; set once at wiring. When absent, speech happens unlogged. */
    @Volatile
    var sink: Sink? = null

    /** Identity of the turn whose speech is in flight; set by the engine per turn. */
    @Volatile
    var turnTag: String? = null

    /** The running phone-control episode's tag, or null while no episode is open. */
    @Volatile
    var currentEpisode: String? = null
        private set

    private val counter = AtomicLong(0L)
    /** A line that was actually played through the synthesiser. */
    fun spoken(by: String, text: String, durationMs: Long) {
        emit(by, text, durationMs, spoken = true)
    }

    /** A line the agent produced but did not voice in this path (terminal reports in bench mode). */
    fun unspoken(by: String, text: String) {
        emit(by, text, durationMs = 0L, spoken = false)
    }

    /**
     * Opens the episode's identity: the goal, as the user said it. Lines recorded between here
     * and [endEpisode] carry this tag, and the sink treats it as a file boundary.
     */
    fun beginEpisode(tag: String) {
        currentEpisode = tag.take(64)
    }

    /** Closes the episode's identity; the next line is attributed to no episode. */
    fun endEpisode() {
        currentEpisode = null
    }

    private fun emit(by: String, text: String, durationMs: Long, spoken: Boolean) {
        val out = sink ?: return
        out.record(
            Line(
                seq = counter.incrementAndGet(),
                atWallClockMs = System.currentTimeMillis(),
                durationMs = durationMs,
                spoken = spoken,
                by = by,
                turn = turnTag,
                episode = currentEpisode,
                text = text,
            ),
        )
    }
}
