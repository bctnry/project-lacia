package dev.lacia.app.settings

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import dev.lacia.core.router.HostedServer

/**
 * The phone's persona library, plus which persona is active.
 *
 * The user asked for personas that survive LLM-only mode, so this store is deliberately device-private
 * storage rather than a server cache: a persona created (or synced) here applies whether the
 * language model is the on-device one or the paired deployment's. Two sources share the list:
 *
 * - `server`: pulled from the paired deployment (at pairing / on sync). Sync replaces ALL
 *   server-sourced rows wholesale — the server is the authority for them, so a rename or edit
 *   there lands here untouched by hand.
 * - `local`: created in the app, editable and deletable anywhere.
 *
 * The active persona is by id; the default is none, which means no prompt and the assistant's
 * standard behaviour.
 */
class PersonaStore(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    data class Persona(
        val id: String,
        val name: String,
        val prompt: String,
        val source: String, // SOURCE_SERVER | SOURCE_LOCAL
    )

    fun all(): List<Persona> = runCatching { decode(preferences.getString(KEY_LIST, null)) }
        .onFailure { android.util.Log.w(TAG, "could not read the persona list", it) }
        .getOrDefault(emptyList())

    fun activeId(): String? = preferences.getString(KEY_ACTIVE, null)
        ?.takeIf { it.isNotBlank() && all().any { persona -> persona.id == it } }

    fun activePrompt(): String? = activeId()
        ?.let { id -> all().firstOrNull { it.id == id }?.prompt }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    fun setActive(id: String?) {
        preferences.edit().putString(KEY_ACTIVE, id.orEmpty()).apply()
    }

    /**
     * Set true when the account library may have changed while the phone could not sync (a
     * failed bootstrap right after pairing, onboarding completing before the pull). The first
     * open of the home screen consumes it with a fresh [dev.lacia.app.server.BootstrapSync];
     * a successful bootstrap clears it wherever the sync ran.
     */
    var pendingBootstrapSync: Boolean
        get() = preferences.getBoolean(KEY_PENDING_BOOTSTRAP, false)
        set(value) = preferences.edit().putBoolean(KEY_PENDING_BOOTSTRAP, value).apply()

    /**
     * Replaces every server-sourced row with [server]'s, keeps local ones, and keeps the active
     * selection when the persona still exists afterwards. Returns the new server count.
     */
    fun syncServer(server: List<HostedServer.Persona>): Int {
        val kept = all().filter { it.source != SOURCE_SERVER }
        val merged = kept + server.map { row ->
            Persona(id = "srv-${row.serverId}", name = row.name, prompt = row.prompt, source = SOURCE_SERVER)
        }
        write(merged)
        val stillThere = preferences.getString(KEY_ACTIVE, null)
            ?.takeIf { it.isNotBlank() && merged.any { persona -> persona.id == it } }
        setActive(stillThere)
        return server.size
    }

    /**
     * Drops local rows whose names the server now owns (they were uploaded by a sync and
     * came back as server personas). Matching is by name because that is the sync identity.
     */
    fun removeLocalByNames(names: Collection<String>) {
        if (names.isEmpty()) return
        val kept = all().filterNot { it.source == SOURCE_LOCAL && it.name in names }
        write(kept)
        val stillThere = preferences.getString(KEY_ACTIVE, null)
            ?.takeIf { it.isNotBlank() && kept.any { persona -> persona.id == it } }
        setActive(stillThere)
    }

    /** A local persona with a made-up id; the caller writes it through [addLocal]. */
    fun addLocal(name: String, prompt: String): Persona {
        val persona = Persona(
            id = "local-" + java.util.UUID.randomUUID().toString().substringBefore('-'),
            name = name.trim().take(64),
            prompt = prompt.trim(),
            source = SOURCE_LOCAL,
        )
        require(persona.name.isNotEmpty()) { "name is empty" }
        require(persona.prompt.isNotEmpty()) { "prompt is empty" }
        write(all() + persona)
        return persona
    }

    fun updateLocal(updated: Persona) {
        require(updated.source == SOURCE_LOCAL) { "only local personas are edited here" }
        write(all().map { if (it.id == updated.id) updated else it })
    }

    fun remove(persona: Persona) {
        write(all().filter { it.id != persona.id })
        if (activeId() == persona.id) setActive(null)
    }

    private fun write(rows: List<Persona>) {
        val array = JSONArray()
        rows.forEach { persona ->
            array.put(
                JSONObject()
                    .put("id", persona.id)
                    .put("name", persona.name)
                    .put("prompt", persona.prompt)
                    .put("source", persona.source),
            )
        }
        preferences.edit().putString(KEY_LIST, array.toString()).apply()
    }

    private fun decode(raw: String?): List<Persona> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        val result = ArrayList<Persona>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val id = row.optString("id")
            val name = row.optString("name")
            result += Persona(
                id = id,
                name = name,
                prompt = row.optString("prompt"),
                source = if (row.optString("source") == SOURCE_LOCAL) SOURCE_LOCAL else SOURCE_SERVER,
            )
            if (id.isBlank() || name.isBlank()) return emptyList()
        }
        return result
    }

    companion object {
        const val TAG = "Lacia.Persona"
        const val FILE = "lacia.personas"
        const val KEY_LIST = "list"
        const val KEY_ACTIVE = "active"
        const val KEY_PENDING_BOOTSTRAP = "pending-bootstrap-sync"
        const val SOURCE_SERVER = "server"
        const val SOURCE_LOCAL = "local"
    }
}
