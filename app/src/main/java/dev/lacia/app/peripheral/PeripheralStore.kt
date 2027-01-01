package dev.lacia.app.peripheral

import android.content.Context

/**
 * The peripherals the user deliberately saved, kept in plain device storage like the
 * other stores. Saving means: show it on the devices screen and reconnect to it after
 * a drop while the app process lives. Scanning finds strangers; the store holds family.
 *
 * Addresses are stable (public-address peripherals, versioned by the contract), so the
 * address is the store key and the name is display-only — the live link reports the
 * firmware-provided truth instead of remembering a scan's first impression.
 */
data class SavedPeripheral(
    val address: String,
    val name: String,
    val savedAtMillis: Long,
    val lastSeenAtMillis: Long,
    /** What the user calls it; null means "use the advertised name". */
    val customName: String? = null,
) {
    val displayName: String get() = customName?.takeIf { it.isNotBlank() } ?: name
}

/** Deliberately separate from the wake/model stores: this is housekeeping for hardware. */
class PeripheralStore(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun saved(): List<SavedPeripheral> =
        preferences.all.entries.mapNotNull { (key, _) ->
            if (!key.startsWith(KEY_PREFIX)) return@mapNotNull null
            val address = key.removePrefix(KEY_PREFIX)
            val raw = preferences.getString(key, null) ?: return@mapNotNull null
            // name \t savedAt \t lastSeenAt [\t customName]; old entries have 3 parts
            val parts = raw.split('\t')
            if (parts.size < 3) return@mapNotNull null
            SavedPeripheral(
                address = address,
                name = parts[0],
                savedAtMillis = parts[1].toLongOrNull() ?: 0L,
                lastSeenAtMillis = parts[2].toLongOrNull() ?: 0L,
                customName = parts.getOrNull(3)?.ifBlank { null },
            )
        }.sortedByDescending { it.savedAtMillis }

    /** Writes the same entry back with one field changed. */
    private fun rewrite(entry: SavedPeripheral) {
        preferences.edit()
            .putString(
                KEY_PREFIX + entry.address,
                "${entry.name}\t${entry.savedAtMillis}\t${entry.lastSeenAtMillis}\t${entry.customName.orEmpty()}",
            )
            .apply()
    }

    fun setCustomName(address: String, customName: String?) {
        val existing = saved().firstOrNull { it.address == address } ?: return
        rewrite(existing.copy(customName = customName?.trim()?.takeIf { it.isNotEmpty() }))
    }

    /** The user-facing name for an address, when the device is known. */
    fun displayName(address: String): String? =
        saved().firstOrNull { it.address == address }?.displayName

    fun save(address: String, name: String, nowMillis: Long) {
        preferences.edit()
            .putString(KEY_PREFIX + address, "$name\t$nowMillis\t$nowMillis")
            .apply()
    }

    fun updateLastSeen(address: String, nowMillis: Long) {
        val existing = saved().firstOrNull { it.address == address } ?: return
        rewrite(existing.copy(lastSeenAtMillis = nowMillis))
    }

    fun remove(address: String) {
        preferences.edit().remove(KEY_PREFIX + address).apply()
    }

    // ---- recordings ----

    /**
     * Whether syncing should drop sessions that are too short, too quiet or a
     * single knock instead of publishing them. On by default: the device's gate
     * opens on any 60 ms transient, so a case bump otherwise becomes a 4-second
     * file in the user's music folder.
     */
    var skipWeakRecordings: Boolean
        get() = preferences.getBoolean(KEY_SKIP_WEAK, true)
        set(value) {
            preferences.edit().putBoolean(KEY_SKIP_WEAK, value).apply()
        }

    /** Input gain the device last reported, so the phone can ask before it connects. */
    fun gainDb(address: String): Int? =
        preferences.getInt(KEY_GAIN + address, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }

    fun setGainDb(address: String, db: Int) {
        preferences.edit().putInt(KEY_GAIN + address, db).apply()
    }

    /**
     * Whether a finished recording is denoised before it is published. On by
     * default: the device's gate only decides *when* to record, so its files
     * always carry the room. The raw copy is archived either way, so this is
     * reversible for anything already stored.
     */
    var denoiseRecordings: Boolean
        get() = preferences.getBoolean(KEY_DENOISE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_DENOISE, value).apply()
        }

    /** "gtcrn" or "dpdfnet"; see SpeechEnhancer.Model. */
    var enhancementModel: String
        get() = preferences.getString(KEY_ENHANCE_MODEL, SpeechEnhancer.Model.GTCRN.wire)
            ?: SpeechEnhancer.Model.GTCRN.wire
        set(value) {
            preferences.edit().putString(KEY_ENHANCE_MODEL, value).apply()
        }

    /** Sessions this phone decided not to publish, so a reconnect does not refetch them. */
    fun skippedSessionIds(address: String): Set<Long> =
        preferences.getString(KEY_SKIPPED + address, null)
            ?.split(',')
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
            .orEmpty()

    fun markSessionSkipped(address: String, sessionId: Long) {
        // Bounded: this only exists to stop refetching recent junk; the device
        // marks them synced anyway, so forgetting an old id is harmless.
        val ids = skippedSessionIds(address).toMutableSet()
        ids.add(sessionId)
        val bounded = ids.sorted().takeLast(SKIPPED_LIMIT)
        preferences.edit().putString(KEY_SKIPPED + address, bounded.joinToString(",")).apply()
    }

    private companion object {
        const val FILE = "lacia.peripherals"
        const val KEY_PREFIX = "device:"
        const val KEY_SKIP_WEAK = "recordings.skip_weak"
        const val KEY_SKIPPED = "recordings.skipped:"
        const val KEY_GAIN = "recordings.gain:"
        const val KEY_DENOISE = "recordings.denoise"
        const val KEY_ENHANCE_MODEL = "recordings.enhance_model"
        const val SKIPPED_LIMIT = 200
    }
}
