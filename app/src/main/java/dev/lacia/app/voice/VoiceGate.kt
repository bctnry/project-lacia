package dev.lacia.app.voice

import android.content.Context
import android.util.Log
import dev.lacia.core.voice.SherpaSpeakerEmbedder
import dev.lacia.core.voice.Voiceprint
import dev.lacia.core.voice.VoiceprintBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * "Only this voice may give orders", stored on the device.
 *
 * The wake word answers to anybody who says it; this decides whether the command that follows is
 * acted on. It runs after recognition, on the whole utterance, because a command is two to five
 * seconds of speech and that is the length at which a speaker model separates voices with any
 * reliability — on a one-and-a-half-second wake phrase the same model confuses people who sound
 * alike often enough that it would be theatre rather than security.
 *
 * The honest limit is worth stating where the code is: a general speaker model at this length
 * rejects most other voices but not a close impersonator, and it can reject the owner on a bad
 * day. It is a gate for a phone that is shared by a household, not authentication.
 */
class VoiceGate(private val context: Context) {

    private val appContext = context.applicationContext
    private val embedder = SherpaSpeakerEmbedder(appContext)
    private val file = File(appContext.filesDir, FILE)

    /** The saved voiceprint, or null when nobody is enrolled. Read per turn so enrolling takes effect at once. */
    fun current(): Voiceprint? = runCatching { load() }
        .onFailure { Log.w(TAG, "could not read the voiceprint", it) }
        .getOrNull()

    fun isEnrolled(): Boolean = file.exists()

    /** Distance between a recording and the enrolled voice, or null if either side is missing. */
    suspend fun score(pcm: ShortArray, print: Voiceprint? = current()): Float? {
        val reference = print ?: return null
        val embedding = embedder.embedding(pcm) ?: return null
        return reference.score(embedding)
    }

    /**
     * Turns three or more recordings into a stored voiceprint.
     *
     * [agreement] is the smallest similarity between any recording and their average; the setup
     * screen shows it so a blurred enrollment can be redone instead of being saved silently.
     */
    suspend fun enroll(recordings: List<ShortArray>): Enrollment {
        val embeddings = recordings.mapNotNull { withContext(Dispatchers.Default) { embedder.embedding(it) } }
            .filter { it.isNotEmpty() }

        val print = VoiceprintBuilder.build(embeddings)
            ?: return Enrollment.Failed("only ${embeddings.size} usable recordings; three are needed")

        val agreement = VoiceprintBuilder.agreement(embeddings)
        return runCatching {
            save(print)
            Enrollment.Saved(
                print = print,
                agreement = agreement,
                used = embeddings.size,
                skipped = recordings.size - embeddings.size,
            )
        }.getOrElse { Enrollment.Failed(it.message ?: "could not save the voiceprint") }
    }

    fun forget() {
        file.delete()
    }

    private fun save(print: Voiceprint) {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        DataOutputStream(temporary.outputStream().buffered()).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(print.centroid.size)
            output.writeInt(print.enrollmentCount)
            output.writeFloat(print.threshold)
            for (value in print.centroid) output.writeFloat(value)
        }
        if (!temporary.renameTo(file)) {
            temporary.copyTo(file, overwrite = true)
            temporary.delete()
        }
        Log.i(TAG, "voiceprint saved: ${print.enrollmentCount} recordings, threshold ${print.threshold}")
    }

    private fun load(): Voiceprint? {
        if (!file.exists()) return null
        DataInputStream(file.inputStream().buffered()).use { input ->
            val magic = input.readInt()
            if (magic != MAGIC) error("not a voiceprint file")
            val version = input.readInt()
            if (version != VERSION) error("unsupported voiceprint version $version")
            val dimension = input.readInt()
            if (dimension !in 1..MAX_DIMENSION) error("implausible embedding size $dimension")
            val count = input.readInt()
            val threshold = input.readFloat()
            val centroid = FloatArray(dimension) { input.readFloat() }
            if (centroid.any { !it.isFinite() }) error("corrupt voiceprint")
            return Voiceprint(centroid = centroid, threshold = threshold, enrollmentCount = count)
        }
    }

    sealed interface Enrollment {
        data class Saved(
            val print: Voiceprint,
            val agreement: Float,
            val used: Int,
            val skipped: Int,
        ) : Enrollment

        data class Failed(val reason: String) : Enrollment
    }

    private companion object {
        const val TAG = "Lacia.Voice"
        const val FILE = "voiceprint.bin"
        const val MAGIC = 0x4C414331 // "LAC1"
        const val VERSION = 1

        /** CAM++ produces 512; the limit only guards against a corrupt file. */
        const val MAX_DIMENSION = 4096
    }
}
