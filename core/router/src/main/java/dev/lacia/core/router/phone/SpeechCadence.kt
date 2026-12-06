package dev.lacia.core.router.phone

/**
 * How chatty the phone agent is allowed to be *while a task is in flight*.
 *
 * The three numbers are the whole policy: the floor between any two spoken lines, the silence
 * stretch after which a work boundary must produce a line, and the budget of status lines per
 * episode. The opening pair (ack and app announcement), the failure notices' own floor and the
 * model's say-holding are separate mechanics; only the pacing numbers live here.
 *
 * Presets are named because mid-task chattiness is a taste the user can change in settings,
 * and a wrong constant here is the difference between a helpful secretary and a phone that
 * never stops narrating. Values:
 *
 * - [minimal]: opening and results carry the episode; progress is rare and late.
 * - [quiet]: occasional, with a wide gap.
 * - [standard]: the shipped, measured behaviour (RESPONSE_REPORT_1's scorecard is on it).
 * - [chatty]: near-per-step narration for a user who wants to follow closely.
 */
data class SpeechCadence(
    val minLineGapMs: Long,
    val maxSilenceMs: Long,
    val statusMaxLines: Int,
    val milestoneLines: Int,
) {
    companion object {
        val minimal = SpeechCadence(minLineGapMs = 30_000, maxSilenceMs = 60_000, statusMaxLines = 6, milestoneLines = 1)
        val quiet = SpeechCadence(minLineGapMs = 25_000, maxSilenceMs = 45_000, statusMaxLines = 10, milestoneLines = 2)
        val standard = SpeechCadence(minLineGapMs = 10_000, maxSilenceMs = 20_000, statusMaxLines = 20, milestoneLines = 2)
        val chatty = SpeechCadence(minLineGapMs = 5_000, maxSilenceMs = 10_000, statusMaxLines = 40, milestoneLines = 2)

        /** The keys the settings screen stores; anything else reads as standard. */
        const val KEY_MINIMAL = "minimal"
        const val KEY_QUIET = "quiet"
        const val KEY_STANDARD = "standard"
        const val KEY_CHATTY = "chatty"

        fun fromKey(key: String?): SpeechCadence = when (key) {
            KEY_MINIMAL -> minimal
            KEY_QUIET -> quiet
            KEY_CHATTY -> chatty
            else -> standard
        }
    }
}
