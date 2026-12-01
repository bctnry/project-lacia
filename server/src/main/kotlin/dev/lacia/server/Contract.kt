package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject

/**
 * The decide wire contract, v1: `contract/agent-decide/v1/spec.md`.
 *
 * The server is deliberately stateless per call: the request carries the full episode
 * state (reasoning in HOSTED_LOOP_PLAN.md §4), so an idempotent repeat gets the same
 * answer and there is no session to expire.
 */

class InvalidRequest(message: String) : Exception(message)

/** The per-step observation a client sends. */
data class DecideRequest(
    val requestId: String,
    /** Client-generated, stable across the steps of one episode; groups server-side logs. Empty = one-step episode. */
    val episodeId: String,
    val goal: String,
    val originalUtterance: String,
    val today: String,
    val installedApps: List<String>?,
    val browsers: List<String>?,
    val step: Int,
    val screen: String,
    /** Base64 JPEG as received, or null when the device had none this step. */
    val screenshotJpeg: String?,
    val history: List<String>,
    val notes: String,
    val unchanged: Boolean,
)

fun parseDecideRequest(body: String): DecideRequest {
    val json = try {
        JSONObject(body)
    } catch (throwable: Throwable) {
        throw InvalidRequest("body is not a JSON object")
    }
    if (json.optInt("protocol", -1) != 1) throw InvalidRequest("protocol must be 1")

    val goal = json.optString("goal").trim()
    if (goal.isEmpty()) throw InvalidRequest("goal is required")

    val today = json.optString("today").trim()
    if (today.isEmpty()) throw InvalidRequest("today is required")

    val screen: String = if (json.isNull("screen")) "" else json.optString("screen")
    if (screen.isEmpty()) throw InvalidRequest("screen is required")

    val step = json.optInt("step", -1)
    if (step < 0) throw InvalidRequest("step must be >= 0")

    val historyJson = json.optJSONArray("history")
        ?: throw InvalidRequest("history must be an array (it may be empty)")
    val history = List(historyJson.length()) { historyJson.optString(it) }

    val stringList: (String) -> List<String>? = { name ->
        val array: JSONArray? = json.optJSONArray(name)
        array?.let { a -> List(a.length()) { a.optString(it) } }
    }

    val screenshot: String? = if (json.isNull("screenshotJpeg")) {
        null
    } else {
        json.optString("screenshotJpeg").ifBlank { null }
    }

    return DecideRequest(
        requestId = json.optString("requestId"),
        episodeId = json.optString("episodeId"),
        goal = goal,
        originalUtterance = json.optString("originalUtterance"),
        today = today,
        installedApps = stringList("installedApps"),
        browsers = stringList("browsers"),
        step = step,
        screen = screen,
        screenshotJpeg = screenshot,
        history = history,
        notes = json.optString("notes"),
        unchanged = json.optBoolean("unchanged", false),
    )
}

/** One normalized action object in the wire vocabulary. Built key by key; see Actions.kt. */
class WireAction(val kind: String, val fields: LinkedHashMap<String, Any?>) {
    fun toJson(): JSONObject {
        val json = JSONObject()
        fields.forEach { (name, value) -> json.put(name, value) }
        return json
    }
}

data class Decided(
    val actions: List<WireAction>,
    /** The model's full reply, set only when it parsed to no actions. */
    val rawReply: String?,
)
