package dev.lacia.core.wake

import kotlinx.coroutines.flow.Flow

/**
 * Always-on keyphrase detection.
 *
 * Two very different things implement this contract and they are worth keeping separate in your
 * head:
 *
 * 1. **System hotword path.** When the app is the default assistant, Android owns the microphone
 *    for hotword purposes and calls into a sandboxed detection service. Nothing in this
 *    interface is involved; see `LaciaVoiceInteractionService` and `HotwordEnrollmentProbe` in
 *    the app module.
 * 2. **In-process path.** A foreground service keeps the mic open and runs a small model over
 *    the PCM stream. That is what this interface is for, and it is the only thing that works
 *    when the app is not the designated assistant.
 *
 * A production model here is a sub-1 MB CNN/TCN over log-mel features, costing well under 5% of
 * one core. Anything heavier drains the battery visibly and gets the app uninstalled.
 */
interface HotwordDetector {

    val keyphrase: String

    /**
     * Emits one [HotwordHit] per detection. Cancelling the returned flow must stop detection
     * and release any resources.
     */
    fun attach(audio: Flow<ShortArray>): Flow<HotwordHit>

    fun release()
}

data class HotwordHit(
    val keyphrase: String,
    val confidence: Float,
    val atMs: Long,
)
