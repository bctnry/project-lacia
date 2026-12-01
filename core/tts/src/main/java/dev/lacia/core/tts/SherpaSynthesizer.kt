package dev.lacia.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mandarin speech, from a VITS model bundled in the APK.
 *
 * The platform engine on this phone exposes only en-US, so Chinese replies were being read by an
 * English voice — when they were read at all. This model is 20 MB of weights and lexicon, loaded
 * from assets by the same sherpa-onnx build the recogniser already uses, which is why it costs no
 * extra native library.
 *
 * Initialisation is lazy and guarded: loading the model takes a second or two, and doing it at app
 * start would slow the first turn for a language the user may never speak.
 */
class SherpaSynthesizer(
    context: Context,
    private val assetDir: String = DEFAULT_ASSET_DIR,
) : Synthesizer {

    private val assets = context.applicationContext.assets
    private val initMutex = Mutex()

    @Volatile
    private var engine: OfflineTts? = null

    @Volatile
    private var track: AudioTrack? = null

    private val stopped = AtomicBoolean(false)

    override suspend fun warmUp() {
        ensureEngine()
    }

    /**
     * Speaks sentence by sentence, starting as soon as the first one is ready.
     *
     * The previous version synthesised every sentence, concatenated them, and only then played
     * anything, so a three-sentence answer sat silent for the whole synthesis and then spoke all
     * at once. Synthesis of sentence n+1 now runs while sentence n is being played; the queue is
     * two deep so a slow sentence does not stall the audio.
     */
    override suspend fun speak(text: String) {
        if (text.isBlank()) return
        val tts = ensureEngine() ?: return

        stopped.set(false)
        // Pieces are short so the first sound arrives quickly; the queue below produces the next
        // one while the current one plays, so there is no silence between them.
        val sentences = SpeechPieces.of(text)
        if (sentences.isEmpty()) return

        Log.i(TAG, "synthesising ${text.length} characters in ${sentences.size} pieces")

        coroutineScope {
            val audio = Channel<com.k2fsa.sherpa.onnx.GeneratedAudio>(capacity = 2)
            val producer = launch(Dispatchers.Default) {
                try {
                    for (sentence in sentences) {
                        if (stopped.get()) break
                        runCatching { tts.generate(sentence, sid = 0, speed = 1.0f) }
                            .onFailure { Log.e(TAG, "a sentence failed to synthesise", it) }
                            .getOrNull()
                            ?.let { audio.send(it) }
                    }
                } finally {
                    audio.close()
                }
            }

            try {
                for (chunk in audio) {
                    if (stopped.get()) break
                    play(chunk.samples, chunk.sampleRate)
                }
            } finally {
                // Barge-in cancels the consumer; the synthesizer must not keep working for a reply
                // nobody is listening to.
                if (stopped.get()) producer.cancel()
            }
        }
    }

    override fun stop() {
        stopped.set(true)
        track?.let { runCatching { it.stop() } }
    }

    override fun release() {
        stopped.set(true)
        track?.let { runCatching { it.release() } }
        track = null
        engine?.release()
        engine = null
    }

    private suspend fun play(samples: FloatArray, sampleRate: Int) {
        if (samples.isEmpty()) return

        val player = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Float.SIZE_BYTES)
            .build()

        track = player
        Log.i(TAG, "playing ${samples.size} samples at $sampleRate Hz")
        try {
            player.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            player.play()

            // Static mode with a blocking write: the play head is the only clock that matters.
            // Polling it is simpler than markers and, unlike a fixed delay, stops early on barge-in.
            val deadline = System.currentTimeMillis() + samples.size * 1000L / sampleRate + 5_000L
            while (!stopped.get() &&
                player.playbackHeadPosition < samples.size &&
                System.currentTimeMillis() < deadline
            ) {
                delay(20)
            }
        } finally {
            if (track === player) track = null
            runCatching { player.stop() }
            runCatching { player.release() }
        }
    }

    private suspend fun ensureEngine(): OfflineTts? {
        engine?.let { return it }

        return initMutex.withLock {
            engine?.let { return it }

            val startedAt = System.currentTimeMillis()
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    OfflineTts(
                        assetManager = assets,
                        config = OfflineTtsConfig(
                            model = OfflineTtsModelConfig(
                                vits = OfflineTtsVitsModelConfig(
                                    model = "$assetDir/$MODEL",
                                    lexicon = "$assetDir/lexicon.txt",
                                    tokens = "$assetDir/tokens.txt",
                                ),
                                numThreads = 2,
                            ),
                            ruleFsts = "$assetDir/date.fst,$assetDir/number.fst,$assetDir/phone.fst",
                            maxNumSentences = 1,
                        ),
                    )
                }.onFailure { Log.e(TAG, "mandarin model failed to load from assets", it) }.getOrNull()
            }

            engine = loaded
            if (loaded != null) {
                Log.i(
                    TAG,
                    "mandarin engine ready in ${System.currentTimeMillis() - startedAt} ms " +
                        "(${loaded.sampleRate()} Hz)",
                )
            }
            loaded
        }
    }

    companion object {
        private const val TAG = "Lacia.TtsZh"
        private const val DEFAULT_ASSET_DIR = "model-tts-zh"
        private const val MODEL = "zh_CN-xiao_ya-medium.onnx"
    }
}
