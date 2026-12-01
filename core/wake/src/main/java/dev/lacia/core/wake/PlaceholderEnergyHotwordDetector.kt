package dev.lacia.core.wake

import dev.lacia.core.audio.EnergyVad
import dev.lacia.core.audio.VoiceActivityDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

/**
 * Stand-in for a real wake-word model: fires after a sustained burst of loud audio.
 *
 * It does not look for a keyphrase. It cannot. It fires when someone closes a car door.
 *
 * It exists for exactly one purpose: letting you test the "hotword fired -> open the mic ->
 * run a turn" path before you have a model, a foreground service, or any understanding of the
 * target device's battery behaviour. Keep it out of anything a person will hear.
 *
 * The real implementation is a small CNN over log-mel frames (openWakeWord, or a Porcupine
 * licence if you want to buy the problem away). Both slot into this class's place.
 */
class PlaceholderEnergyHotwordDetector(
    override val keyphrase: String = "hey lacia",
    private val vad: VoiceActivityDetector = EnergyVad(),
    private val minSpeechMs: Long = 240,
    private val blockDurationMs: Long = 20,
    private val refractoryMs: Long = 1_000,
) : HotwordDetector {

    @Volatile
    private var released = false

    override fun attach(audio: Flow<ShortArray>): Flow<HotwordHit> = flow {
        var speechRunMs = 0L
        var elapsedMs = 0L
        var lastHitMs = Long.MIN_VALUE

        audio.collect { block ->
            if (released) return@collect
            elapsedMs += blockDurationMs

            if (vad.isSpeech(block)) speechRunMs += blockDurationMs else speechRunMs = 0

            val refractoryElapsed = lastHitMs == Long.MIN_VALUE || elapsedMs - lastHitMs >= refractoryMs
            if (speechRunMs >= minSpeechMs && refractoryElapsed) {
                speechRunMs = 0
                lastHitMs = elapsedMs
                emit(HotwordHit(keyphrase = keyphrase, confidence = 0.5f, atMs = elapsedMs))
            }
        }
    }

    override fun release() {
        released = true
    }
}
