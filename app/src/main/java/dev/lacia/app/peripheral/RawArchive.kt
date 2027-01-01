package dev.lacia.app.peripheral

import java.io.File

/**
 * The device's own copy of what it heard, kept on the phone after denoising.
 *
 * Published recordings are the enhanced ones; that is what the user listens to,
 * but an over-suppressed word cannot be recovered from them. So the raw WAV is
 * kept here — app-private, never in `Music/Recordings`, not visible to other
 * players — and the size is bounded so this cannot grow without limit.
 *
 * Files keep the device's naming (`r00000042.wav`) under a per-peripheral folder,
 * so a recording maps back to its raw copy by the same address + session id.
 *
 * Pure file handling on purpose: no Android types, so the pruning rule is
 * unit-testable.
 */
class RawArchive(private val root: File) {

    fun file(address: String, sessionId: Long): File =
        File(File(root, address.replace(':', '_')), "r%08d.wav".format(sessionId))

    /** Copies [source] in place; false when it could not be stored. */
    fun keep(source: File, address: String, sessionId: Long): Boolean = runCatching {
        val target = file(address, sessionId)
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
        true
    }.getOrDefault(false)

    fun delete(address: String, sessionId: Long) {
        file(address, sessionId).delete()
    }

    fun sizeBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /**
     * Deletes the oldest raw copies until the archive fits in [capBytes]. Called
     * after every keep(), so the bound holds without a background job.
     */
    fun prune(capBytes: Long = DEFAULT_CAP_BYTES): Int {
        val files = root.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
            .toList()
        var total = files.sumOf { it.length() }
        var deleted = 0
        for (file in files) {
            if (total <= capBytes) break
            val size = file.length()
            if (file.delete()) {
                total -= size
                deleted++
            }
        }
        return deleted
    }

    companion object {
        /**
         * 128 MB is roughly 800 five-second clips, or a couple of hours of
         * continuous speech, which is well past the point where an old raw copy
         * is worth the storage.
         */
        const val DEFAULT_CAP_BYTES = 128L * 1024 * 1024
    }
}
