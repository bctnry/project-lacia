package dev.lacia.app.peripheral

import android.content.Context
import java.io.File

/**
 * Where synced sessions live on the phone: one folder per peripheral, one WAV
 * per session (`r<id>.wav`, the same names the device uses, which also makes
 * resume simply "the file's current length"). Files are only ever created here
 * by a completed-enough transfer; the UI treats presence as "on the phone".
 */
class SessionFiles(context: Context) {

    private val root = File(context.filesDir, "peripherals")

    fun deviceDir(address: String): File =
        File(root, address.replace(':', '_')).apply { mkdirs() }

    fun sessionFile(address: String, sessionId: Long): File =
        File(deviceDir(address), "r%08d.wav".format(sessionId))

    /** Session ids already present locally (complete or partial-but-resumable). */
    fun downloaded(address: String): Set<Long> {
        val dir = deviceDir(address)
        return dir.listFiles()
            ?.mapNotNull { file ->
                Regex("r(\\d{8})\\.wav").find(file.name)?.groupValues?.get(1)?.toLongOrNull()
            }
            ?.toSet()
            .orEmpty()
    }

    /** True when the local copy holds the whole session the device reported. */
    fun isComplete(address: String, sessionId: Long, expectedBytes: Long): Boolean =
        sessionFile(address, sessionId).length() >= expectedBytes

    /** (address, file) for every private copy, used by the MediaStore migration. */
    fun privateFiles(): List<Pair<String, File>> =
        root.listFiles()
            ?.flatMap { dir ->
                val address = dir.name.replace('_', ':')
                dir.listFiles()?.map { address to it }.orEmpty()
            }
            .orEmpty()

    fun delete(address: String, sessionId: Long) {
        sessionFile(address, sessionId).delete()
    }
}
