package dev.lacia.core.tts

import dev.lacia.core.common.SpeechLog
import java.io.File

/**
 * Writes the speech record as one JSONL file per episode.
 *
 * A new file opens whenever the episode tag changes, so the recording of one phone-control task
 * can be pulled and read as a unit even in a process that has run many tasks:
 * `files/speech/speech-<stamp>-<goal-slug>.jsonl`. Lines carry the full [SpeechLog.Line] shape as
 * JSON — hand-escaped, because this must also run in JVM unit tests where no JSON library sits on
 * the classpath, and the fields are plain strings.
 *
 * Files are never pruned here: how many recordings to keep is a product decision, not a property
 * of writing them, and silently deleting someone's transcript is how debugging data disappears.
 */
class FileSpeechLogSink(private val directory: File) : SpeechLog.Sink {

    private val lock = Any()
    private var currentEpisode: String? = null
    private var currentFile: File? = null

    override fun record(line: SpeechLog.Line) {
        synchronized(lock) {
            val episode = line.episode
            if (episode != null) {
                if (episode != currentEpisode) rotate(episode)
            } else if (currentEpisode != null) {
                currentEpisode = null
                currentFile = null
            }
            val file = currentFile ?: return
            runCatching {
                file.appendText(toJson(line) + "\n")
            }
        }
    }

    private fun rotate(episode: String) {
        currentEpisode = episode
        directory.mkdirs()
        val stamp = java.time.LocalDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        currentFile = File(directory, "speech-$stamp-${slug(episode)}.jsonl")
    }

    /** A file-safe short form of the goal: letters and digits kept, the rest collapsed. */
    private fun slug(episode: String): String {
        val cleaned = episode.map { if (it.isLetterOrDigit()) it else "-" }.joinToString("")
            .replace(Regex("-+"), "-").trim('-')
        return cleaned.take(40).ifEmpty { "episode" }
    }

    private fun toJson(line: SpeechLog.Line): String = buildString {
        append("{\"seq\":").append(line.seq)
        append(",\"at\":").append(line.atWallClockMs)
        append(",\"dur\":").append(line.durationMs)
        append(",\"spoken\":").append(line.spoken)
        append(",\"by\":\"").append(escape(line.by)).append('"')
        append(",\"turn\":").append(line.turn?.let { "\"" + escape(it) + "\"" } ?: "null")
        append(",\"episode\":").append(line.episode?.let { "\"" + escape(it) + "\"" } ?: "null")
        append(",\"text\":\"").append(escape(line.text)).append("\"}")
    }

    /** The escapes JSON needs for a string: quote, backslash, the usual controls. */
    private fun escape(text: String): String = buildString {
        for (character in text) {
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character < ' ') append("\\u%04x".format(character.code)) else append(character)
            }
        }
    }
}
