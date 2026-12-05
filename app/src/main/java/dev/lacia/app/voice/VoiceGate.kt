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
 * "Only these voices may give orders", stored on the device — now several of them, each with its
 * own permissions.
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
 *
 * Prints live as one file per name under `voiceprints/`, each self-contained. What a voice may
 * do is stored beside them in a preferences file ([PermissionsKeys.PERMISSIONS_FILE], currently
 * one key: whether that voice may act on the phone through the phone-control skill). A print
 * enrolled over voice command starts *without* phone control except for the very first one —
 * the one print that existed before there were permissions is the phone's owner by definition.
 *
 * The single-print format predates names and permissions: a legacy `voiceprint.bin` is migrated
 * into `default` with full permissions on first touch, so the pre-existing enrollment keeps
 * working without anyone doing anything.
 */
class VoiceGate(private val context: Context) {

    private val appContext = context.applicationContext
    private val embedder = SherpaSpeakerEmbedder(appContext)
    private val dir = File(appContext.filesDir, DIR)
    private val legacyFile = File(appContext.filesDir, LEGACY_FILE)
    private val permissions = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** One enrolled voice matched by the utterance. */
    data class Match(
        val name: String,
        val print: Voiceprint,
        val score: Float,
    )

    /** The names of every enrolled voice. Migrates the legacy print on first read. */
    fun prints(): List<String> {
        migrateLegacyIfNeeded()
        return dir.listFiles { file -> file.extension == EXT }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            .orEmpty()
    }

    fun isEnrolled(): Boolean {
        migrateLegacyIfNeeded()
        return prints().isNotEmpty()
    }

    /** Does the print exist by this (already-user-facing) name? */
    fun exists(name: String): Boolean = printFile(name).exists()

    /**
     * Scores one recording against every enrolled voice, once embedded, and returns the closest
     * print that clears its own threshold — or null when none does. Null also when nobody is
     * enrolled: the engine treats that as "the gate is off".
     */
    suspend fun match(pcm: ShortArray): Match? {
        val names = prints()
        if (names.isEmpty()) return null

        val embedding = withContext(Dispatchers.Default) { embedder.embedding(pcm) } ?: return null
        var best: Match? = null
        for (name in names) {
            val print = runCatching { load(printFile(name)) }.getOrNull() ?: continue
            val score = print.score(embedding) ?: continue
            if (score < print.threshold) continue
            if (best == null || score > best.score) best = Match(name, print, score)
        }
        return best
    }

    /** Score against one specific print, or null when either side is missing. */
    suspend fun score(pcm: ShortArray, print: Voiceprint?): Float? {
        val reference = print ?: return null
        val embedding = withContext(Dispatchers.Default) { embedder.embedding(pcm) } ?: return null
        return reference.score(embedding)
    }

    /**
     * Turns three or more recordings into a stored voiceprint under [name].
     *
     * [agreement] is the smallest similarity between any recording and their average; the setup
     * screen shows it so a blurred enrollment can be redone instead of being saved silently.
     * Enrolling the phone's first print grants it phone control; later ones start without it —
     * the owner grants them deliberately.
     */
    suspend fun enroll(name: String, recordings: List<ShortArray>): Enrollment {
        val clean = sanitizeName(name)
            ?: return Enrollment.Failed("the name is empty")
        if (exists(clean)) return Enrollment.Failed("a voice called \u201C$clean\u201D is already enrolled")

        val embeddings = recordings.mapNotNull { withContext(Dispatchers.Default) { embedder.embedding(it) } }
            .filter { it.isNotEmpty() }

        val print = VoiceprintBuilder.build(embeddings)
            ?: return Enrollment.Failed("only ${embeddings.size} usable recordings; three are needed")

        val agreement = VoiceprintBuilder.agreement(embeddings)
        val first = prints().isEmpty()
        return runCatching {
            save(clean, print)
            if (first) setPhoneControl(clean, allowed = true)
            Enrollment.Saved(
                name = clean,
                print = print,
                agreement = agreement,
                used = embeddings.size,
                skipped = recordings.size - embeddings.size,
            )
        }.getOrElse { Enrollment.Failed(it.message ?: "could not save the voiceprint") }
    }

    /** Deletes one voice and its permissions; an unknown name is a harmless no-op. */
    fun forget(name: String) {
        printFile(name).delete()
        permissions.edit().remove(phoneControlKey(name)).apply()
        Log.i(TAG, "voiceprint deleted: $name")
    }

    // ------------------------------------------------------------- permissions

    /** Whether this voice may act on the phone through the phone-control skill. */
    fun phoneControlAllowed(name: String): Boolean {
        migrateLegacyIfNeeded()
        return permissions.getBoolean(phoneControlKey(name), false)
    }

    fun setPhoneControl(name: String, allowed: Boolean) {
        permissions.edit().putBoolean(phoneControlKey(name), allowed).apply()
        Log.i(TAG, "phone control for \u201C$name\u201D: $allowed")
    }

    // ------------------------------------------------------------- storage

    private fun printFile(name: String): File = File(dir, "$name.$EXT")

    private fun save(name: String, print: Voiceprint) {
        dir.mkdirs()
        val file = printFile(name)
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
        Log.i(TAG, "voiceprint saved: \u201C$name\u201D, ${print.enrollmentCount} recordings, threshold ${print.threshold}")
    }

    private fun load(file: File): Voiceprint? {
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

    /**
     * The single-print era kept one file without a name and without permissions. It becomes the
     * `default` voice with phone control — that enrollment predates the whole idea of separate
     * voices, so whoever it belongs to is the phone's owner.
     */
    private fun migrateLegacyIfNeeded() {
        if (!legacyFile.exists()) return
        runCatching {
            val print = load(legacyFile) ?: error("unreadable")
            dir.mkdirs()
            val target = File(dir, "$LEGACY_NAME.$EXT")
            legacyFile.copyTo(target, overwrite = true)
            setPhoneControl(LEGACY_NAME, allowed = true)
            legacyFile.delete()
            Log.i(TAG, "legacy voiceprint migrated to \u201C$LEGACY_NAME\u201D")
        }.onFailure { Log.w(TAG, "could not migrate the legacy voiceprint", it) }
    }

    /** Filesystem-safe shortening: separators and control characters out, length capped. */
    private fun sanitizeName(raw: String): String? =
        raw.trim()
            .replace(Regex("[/\\\\\\p{Cntrl}]"), "\u2011")
            .takeIf { it.isNotBlank() }
            ?.take(MAX_NAME)

    private fun phoneControlKey(name: String) = "phone-control:$name"

    sealed interface Enrollment {
        data class Saved(
            val name: String,
            val print: Voiceprint,
            val agreement: Float,
            val used: Int,
            val skipped: Int,
        ) : Enrollment

        data class Failed(val reason: String) : Enrollment
    }

    private companion object {
        const val TAG = "Lacia.Voice"
        const val DIR = "voiceprints"
        const val EXT = "vcf"
        const val LEGACY_FILE = "voiceprint.bin"
        const val LEGACY_NAME = "default"
        const val PREFS = "lacia.voiceprint-permissions"
        const val MAGIC = 0x4C414331 // "LAC1"
        const val VERSION = 1
        const val MAX_NAME = 64

        /** CAM++ produces 512; the limit only guards against a corrupt file. */
        const val MAX_DIMENSION = 4096
    }
}
