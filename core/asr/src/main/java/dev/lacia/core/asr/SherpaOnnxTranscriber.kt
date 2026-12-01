package dev.lacia.core.asr

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The real transcriber. Not implemented yet — this class is a signpost with instructions.
 *
 * sherpa-onnx is the practical choice on Android because it is a single `.so` plus an `.onnx`
 * model, it streams, and it runs a phone-class Zipformer well below real time. Whisper via
 * whisper.cpp is the alternative if you want multilingual from one model and can afford the
 * memory and the non-streaming behaviour.
 *
 * Steps to make this real:
 *
 * 1. Add the dependency. The Android artifact is published to Maven Central; pin the version
 *    rather than using `+`:
 *
 *        dependencies { implementation("com.k2fsa.sherpa.onnx:sherpa-onnx-android:<version>") }
 *
 * 2. Drop a streaming model into `app/src/main/assets/` — see `models/README.md` for the exact
 *    files and where to get them. Keep it out of git; the model is 40-80 MB.
 *
 * 3. Create the recognizer once, not per turn. Model load is 100-500 ms and it is the single
 *    biggest latency spike in a naive implementation.
 *
 * 4. Feed `pcm` into it frame by frame, emitting [AsrEvent.Partial] on each changed hypothesis
 *    and [AsrEvent.Final] when the stream ends or the recognizer reports an endpoint.
 */
class SherpaOnnxTranscriber(
    private val modelAssetDir: String = "sherpa-onnx-streaming-zipformer-en",
) : Transcriber {

    override fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent> = flow {
        emit(
            AsrEvent.Error(
                reason = "sherpa-onnx transcriber is not wired up yet (modelAssets=$modelAssetDir). " +
                    "See SherpaOnnxTranscriber's KDoc, or keep using MockTranscriber.",
            ),
        )
    }
}
