package dev.lacia.app.peripheral

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File

/**
 * Where synced recordings live on the phone: the system's designated recordings
 * area, `Music/Recordings/Lacia/<device>/r00000005.wav`, contributed through
 * MediaStore so every music/files app can see and play them without Lacia.
 *
 * No storage permission is needed: the app only writes and reads media it
 * contributed itself (scoped storage, API 29+).
 */
class PublishedRecordings(context: Context) {

    data class LocalRecording(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long,
        val recordedAtSeconds: Long,
        val address: String,
        val sessionId: Long,
    )

    private val resolver = context.applicationContext.contentResolver

    private fun relativePath(address: String): String =
        "$BASE/${address.replace(':', '_')}/"

    /** Copies one finished session into MediaStore, atomically (IS_PENDING). */
    fun publish(address: String, sessionId: Long, source: File, recordedAtMillis: Long, albumTitle: String?): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "r%08d.wav".format(sessionId))
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath(address))
            // Audio DATE_TAKEN is seconds on AOSP; DATE_ADDED likewise.
            put(MediaStore.Audio.Media.DATE_TAKEN, recordedAtMillis / 1000)
            put(MediaStore.Audio.Media.IS_MUSIC, 0)
            // The user's peripheral name rides along so other players can group them.
            put(MediaStore.Audio.Media.ALBUM, albumTitle ?: "Lacia")
            put(MediaStore.Audio.Media.ARTIST, "Lacia")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: return false
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            // Setting DATE_TAKEN at insert does not stick for audio: MediaProvider
            // leaves it 0 and derives nothing from a tag-less WAV. Try again now
            // that the row is visible; the sort below does not depend on it.
            values.put(MediaStore.Audio.Media.DATE_TAKEN, recordedAtMillis / 1000)
            resolver.update(uri, values, null, null)
            true
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    /** Removes a published recording from MediaStore; true when it is gone. */
    fun delete(uri: android.net.Uri): Boolean =
        runCatching { resolver.delete(uri, null, null) > 0 }.getOrDefault(false)

    /** Size of the published copy for one session, or null when absent. */
    fun sizeOf(address: String, sessionId: Long): Long? {
        val selection = "${MediaStore.Audio.Media.RELATIVE_PATH}=? AND " +
            "${MediaStore.Audio.Media.DISPLAY_NAME}=?"
        val args = arrayOf(relativePath(address), "r%08d.wav".format(sessionId))
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media.SIZE),
            selection, args, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return null
    }

    /** sessionId → published size for one device, in one query. */
    fun sizesFor(address: String): Map<Long, Long> {
        val sizes = HashMap<Long, Long>()
        val selection = "${MediaStore.Audio.Media.RELATIVE_PATH}=?"
        val args = arrayOf(relativePath(address))
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE),
            selection, args, null,
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameColumn) ?: continue
                val id = Regex("r(\\d{8})\\.wav").find(name)?.groupValues?.get(1)?.toLongOrNull()
                    ?: continue
                sizes[id] = cursor.getLong(sizeColumn)
            }
        }
        return sizes
    }

    /** Every recording this app contributed, newest first. Works offline. */
    fun all(): List<LocalRecording> {
        val recordings = ArrayList<LocalRecording>()
        val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$BASE/%")
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_TAKEN,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.RELATIVE_PATH,
            ),
            selection, args,
            // DATE_TAKEN is 0 for rows this app inserted (see publish()), so it
            // alone collapses into insertion order; DATE_ADDED keeps the newest
            // recording at the top either way.
            "${MediaStore.Audio.Media.DATE_TAKEN} DESC, ${MediaStore.Audio.Media.DATE_ADDED} DESC",
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val takenColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_TAKEN)
            val addedColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                val displayName = cursor.getString(nameColumn) ?: continue
                val sessionId = Regex("r(\\d{8})\\.wav").find(displayName)
                    ?.groupValues?.get(1)?.toLongOrNull() ?: continue
                val path = cursor.getString(pathColumn) ?: continue
                val address = path.removePrefix("$BASE/").trimEnd('/').replace('_', ':')
                val taken = cursor.getLong(takenColumn)
                val added = cursor.getLong(addedColumn)
                recordings.add(
                    LocalRecording(
                        uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idColumn)),
                        displayName = displayName,
                        sizeBytes = cursor.getLong(sizeColumn),
                        recordedAtSeconds = if (taken > 0) taken else added,
                        address = address,
                        sessionId = sessionId,
                    )
                )
            }
        }
        return recordings
    }

    companion object {
        /** The system's recordings area, with a Lacia subfolder as requested. */
        const val BASE = "Music/Recordings/Lacia"
    }
}
