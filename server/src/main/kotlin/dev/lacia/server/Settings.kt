package dev.lacia.server

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Per-account key/value settings shared by every device paired to the account: the UI
 * language, speech preferences, and anything else the phone wants to follow the user
 * rather than the handset. Values are JSON scalars (string, number, boolean); the phone
 * owns the key names, the server only keeps the library and its ownership.
 *
 * Conflict policy is last-write-wins per key: a write replaces the key's value and
 * timestamp as a whole. That is honest for settings, which are small and edited by one
 * person; it is not a merge protocol.
 */
class SettingsStore(private val data: Db) {

    data class Entry(val key: String, val valueJson: String, val updatedAt: String)

    fun all(userId: Long): List<Entry> = data.use { connection ->
        connection.prepareStatement(
            "SELECT key, value_json, updated_at FROM user_settings WHERE user_id = ? ORDER BY key",
        ).use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                val entries = ArrayList<Entry>()
                while (rows.next()) {
                    entries += Entry(rows.getString(1), rows.getString(2), rows.getString(3))
                }
                entries
            }
        }
    }

    /**
     * Applies one batch atomically: a null value deletes the key, anything else upserts
     * it. Returns nothing; the caller re-reads the map, which keeps the delete and the
     * write paths from having to agree on a return shape.
     */
    fun merge(userId: Long, changes: Map<String, String?>): Unit = data.transaction { connection ->
        if (changes.isEmpty()) return@transaction
        val now = Secrets.now()
        changes.forEach { (key, valueJson) ->
            if (valueJson == null) {
                connection.prepareStatement("DELETE FROM user_settings WHERE user_id = ? AND key = ?").use {
                    it.setLong(1, userId)
                    it.setString(2, key)
                    it.executeUpdate()
                }
            } else {
                connection.prepareStatement(
                    "INSERT INTO user_settings(user_id, key, value_json, updated_at) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT (user_id, key) DO UPDATE SET " +
                        "value_json = excluded.value_json, updated_at = excluded.updated_at",
                ).use {
                    it.setLong(1, userId)
                    it.setString(2, key)
                    it.setString(3, valueJson)
                    it.setString(4, now)
                    it.executeUpdate()
                }
            }
        }
        connection.prepareStatement(
            "INSERT INTO settings_meta(user_id, updated_at) VALUES (?, ?) " +
                "ON CONFLICT (user_id) DO UPDATE SET updated_at = excluded.updated_at",
        ).use {
            it.setLong(1, userId)
            it.setString(2, now)
            it.executeUpdate()
        }
    }

    /**
     * Fresh-install seeding: inserts keys that do not exist yet and leaves existing values
     * alone. The onboarding language chosen before pairing is a default, not an override —
     * another device's deliberate choice must survive a new phone joining the account.
     */
    fun seed(userId: Long, changes: Map<String, String?>): Int = data.transaction { connection ->
        val values = changes.filterValues { it != null }
        if (values.isEmpty()) return@transaction 0
        val now = Secrets.now()
        var inserted = 0
        values.forEach { (key, valueJson) ->
            connection.prepareStatement(
                "INSERT INTO user_settings(user_id, key, value_json, updated_at) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT (user_id, key) DO NOTHING",
            ).use {
                it.setLong(1, userId)
                it.setString(2, key)
                it.setString(3, valueJson!!)
                it.setString(4, now)
                inserted += it.executeUpdate()
            }
        }
        if (inserted > 0) {
            connection.prepareStatement(
                "INSERT INTO settings_meta(user_id, updated_at) VALUES (?, ?) " +
                    "ON CONFLICT (user_id) DO UPDATE SET updated_at = excluded.updated_at",
            ).use {
                it.setLong(1, userId)
                it.setString(2, now)
                it.executeUpdate()
            }
        }
        inserted
    }

    /** The payload both the device API and the tests read. */
    fun payload(userId: Long): JSONObject {
        val entries = all(userId)
        val settings = JSONObject()
        var newest: String? = null
        val marker = data.use { connection ->
            connection.prepareStatement("SELECT updated_at FROM settings_meta WHERE user_id = ?").use {
                it.setLong(1, userId)
                it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        }
        entries.forEach { entry ->
            val value = runCatching { JSONTokener(entry.valueJson).nextValue() }
                .onFailure { System.err.println("stored setting ${entry.key} is unreadable: ${it.message}") }
                .getOrElse { JSONObject.NULL }
            settings.put(entry.key, value)
            if (newest == null || entry.updatedAt > newest!!) newest = entry.updatedAt
        }
        return JSONObject()
            .put("settings", settings)
            .put("updatedAt", marker ?: newest ?: JSONObject.NULL)
    }
}

/**
 * The wire rules for settings. They are deliberately narrow: a settings map is not a
 * document store, and a key that cannot be typed on a phone is a key the phone should
 * not have invented.
 */
object SettingsRules {

    const val MAX_KEYS_PER_REQUEST = 128
    const val MAX_VALUE_BYTES = 8 * 1024
    const val MAX_BODY_BYTES = 64L * 1024

    private val KEY = Regex("[a-z0-9][a-z0-9_.-]{0,63}")

    fun keyValid(key: String): Boolean = KEY.matches(key)

    /**
     * Encodes one JSON value as the text stored in the row. Only scalars are accepted:
     * a nested object would make the map a configuration document, and the conflict
     * policy above stops making sense.
     */
    fun encode(value: Any): String? = when (value) {
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> null
    }

    fun decode(value: String): Any? = try {
        JSONTokener(value).nextValue()
    } catch (broken: JSONException) {
        null
    }
}
