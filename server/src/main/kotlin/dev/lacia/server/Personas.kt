package dev.lacia.server

import java.sql.Timestamp

/**
 * Per-account assistant personas: named free-text prompts the user composes in the dashboard
 * and the paired phone pulls at login and on sync. The phone decides when each applies; this
 * store only keeps the library and its ownership.
 *
 * Name is unique per account (`UNIQUE (user_id, name)`) because the phone keys its active
 * choice by name across syncs — a row's numeric id may change between deployments, but a name
 * survives.
 */
class PersonasStore(private val db: Db) {

    data class Persona(
        val id: Long,
        val name: String,
        val prompt: String,
        val updatedAt: String,
    )

    fun list(userId: Long): List<Persona> = db.use { connection ->
        connection.prepareStatement(
            "SELECT id, name, prompt, updated_at FROM personas WHERE user_id = ? ORDER BY name",
        ).use { statement ->
            statement.setLong(1, userId)
            statement.executeQuery().use { rows ->
                val result = ArrayList<Persona>()
                while (rows.next()) {
                    result += Persona(
                        id = rows.getLong("id"),
                        name = rows.getString("name"),
                        prompt = rows.getString("prompt"),
                        updatedAt = rows.getString("updated_at"),
                    )
                }
                result
            }
        }
    }

    @Throws(IllegalStateException::class)
    fun create(userId: Long, name: String, prompt: String): Long {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty()) { "name is empty" }
        require(trimmedName.length <= NAME_MAX) { "name too long" }
        val now = Timestamp(System.currentTimeMillis()).toInstant().toString()
        return db.transaction { connection ->
            val exists = connection.prepareStatement(
                "SELECT id FROM personas WHERE user_id = ? AND name = ?",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.setString(2, trimmedName)
                statement.executeQuery().use { rows -> rows.next() }
            }
            if (exists) throw IllegalStateException("a persona with that name already exists")
            connection.prepareStatement(
                "INSERT INTO personas (user_id, name, prompt, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.setString(2, trimmedName)
                statement.setString(3, prompt.trim())
                statement.setString(4, now)
                statement.setString(5, now)
                statement.executeUpdate()
            }
            db.lastId(connection)
        }
    }

    /** Own-row update only: the WHERE carries the user, so a foreign id is a no-op. */
    fun update(userId: Long, id: Long, name: String, prompt: String): Boolean {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty()) { "name is empty" }
        require(trimmedName.length <= NAME_MAX) { "name too long" }
        val now = Timestamp(System.currentTimeMillis()).toInstant().toString()
        return db.transaction { connection ->
            // A rename colliding with the account's other persona fails rather than merging.
            val clash = connection.prepareStatement(
                "SELECT id FROM personas WHERE user_id = ? AND name = ? AND id <> ?",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.setString(2, trimmedName)
                statement.setLong(3, id)
                statement.executeQuery().use { rows -> rows.next() }
            }
            if (clash) throw IllegalStateException("a persona with that name already exists")
            connection.prepareStatement(
                "UPDATE personas SET name = ?, prompt = ?, updated_at = ? WHERE id = ? AND user_id = ?",
            ).use { statement ->
                statement.setString(1, trimmedName)
                statement.setString(2, prompt.trim())
                statement.setString(3, now)
                statement.setLong(4, id)
                statement.setLong(5, userId)
                statement.executeUpdate() > 0
            }
        }
    }

    data class Draft(val name: String, val prompt: String)

    /**
     * Create-or-update by name, in one transaction. Used by the sync endpoint: a phone
     * uploading a persona it composed locally lands it in the account library, and a
     * repeat upload replaces the prompt. Identity is the name — the account already
     * enforces name uniqueness.
     */
    fun upsertAll(userId: Long, drafts: List<Draft>): Int = db.transaction { connection ->
        val now = Timestamp(System.currentTimeMillis()).toInstant().toString()
        drafts.forEach { draft ->
            val existing = connection.prepareStatement(
                "SELECT id FROM personas WHERE user_id = ? AND name = ?",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.setString(2, draft.name)
                statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
            }
            if (existing == null) {
                connection.prepareStatement(
                    "INSERT INTO personas (user_id, name, prompt, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
                ).use { statement ->
                    statement.setLong(1, userId)
                    statement.setString(2, draft.name)
                    statement.setString(3, draft.prompt)
                    statement.setString(4, now)
                    statement.setString(5, now)
                    statement.executeUpdate()
                }
            } else {
                connection.prepareStatement(
                    "UPDATE personas SET prompt = ?, updated_at = ? WHERE id = ? AND user_id = ?",
                ).use { statement ->
                    statement.setString(1, draft.prompt)
                    statement.setString(2, now)
                    statement.setLong(3, existing)
                    statement.setLong(4, userId)
                    statement.executeUpdate()
                }
            }
        }
        drafts.size
    }

    /** The account's active persona name, or null. Resolution against the library is the caller's job. */
    fun active(userId: Long): String? = db.use { connection ->
        connection.prepareStatement("SELECT name FROM active_personas WHERE user_id = ?").use { statement ->
            statement.setLong(1, userId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    /** Sets or clears the shared selection. The caller validates the name against the library. */
    fun setActive(userId: Long, name: String?): Unit = db.transaction { connection ->
        if (name == null) {
            connection.prepareStatement("DELETE FROM active_personas WHERE user_id = ?").use { statement ->
                statement.setLong(1, userId)
                statement.executeUpdate()
            }
        } else {
            connection.prepareStatement(
                "INSERT INTO active_personas(user_id, name, updated_at) VALUES (?, ?, ?) " +
                    "ON CONFLICT (user_id) DO UPDATE SET name = excluded.name, updated_at = excluded.updated_at",
            ).use { statement ->
                statement.setLong(1, userId)
                statement.setString(2, name)
                statement.setString(3, Secrets.now())
                statement.executeUpdate()
            }
        }
    }

    fun delete(userId: Long, id: Long): Boolean = db.use { connection ->
        connection.prepareStatement("DELETE FROM personas WHERE id = ? AND user_id = ?").use { statement ->
            statement.setLong(1, id)
            statement.setLong(2, userId)
            statement.executeUpdate() > 0
        }
    }

    companion object {
        const val NAME_MAX = 64
        const val PER_SYNC_MAX = 32
        const val PROMPT_MAX_BYTES = 16 * 1024
    }
}
