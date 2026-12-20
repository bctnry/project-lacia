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

/** The current item of the client's plan, sent so the server can verify a form against it. */
data class PlanItem(
    val name: String,
    /** field name -> expected value, exactly as written in the goal (case-insensitive compare at verify time) */
    val fields: Map<String, String>,
    val index: Int,
    val total: Int,
)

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
    /** The item the client believes it is filling, when the goal decomposes into several.
     *  Absent or unparseable means "no plan" — verification is skipped, never failed. */
    val plan: PlanItem?,
)

fun parseDecideRequest(body: String): DecideRequest {
    // Structured-input caps: every array and long field is bounded so a valid-looking
    // request cannot smuggle megabytes of junk past the body cap (10 steps of history,
    // 240 lines each, is generous; the loop sends a 10-line tail).
    val json = try {
        JSONObject(body)
    } catch (throwable: Throwable) {
        throw InvalidRequest("body is not a JSON object")
    }
    if (json.optInt("protocol", -1) != 1) throw InvalidRequest("protocol must be 1")

    val goal = json.optString("goal").trim()
    if (goal.isEmpty() || goal.length > 4_096) throw InvalidRequest("goal is required (max 4096 characters)")

    val today = json.optString("today").trim()
    if (today.isEmpty() || today.length > 64) throw InvalidRequest("today is required (max 64 characters)")

    val screen: String = if (json.isNull("screen")) "" else json.optString("screen")
    if (screen.isEmpty()) throw InvalidRequest("screen is required")
    if (screen.length > 200_000) throw InvalidRequest("screen is too large (max 200000 characters)")

    val step = json.optInt("step", -1)
    if (step < 0) throw InvalidRequest("step must be >= 0")

    val historyJson = json.optJSONArray("history")
        ?: throw InvalidRequest("history must be an array (it may be empty)")
    if (historyJson.length() > 240) throw InvalidRequest("history has too many entries (max 240)")
    val history = List(historyJson.length()) { historyJson.optString(it).take(4_000) }

    val installedApps: List<String>? = json.optJSONArray("installedApps")?.let { array ->
        if (array.length() > 512) throw InvalidRequest("installedApps has too many entries (max 512)")
        List(array.length()) { array.optString(it).take(256) }
    }
    val browsers: List<String>? = json.optJSONArray("browsers")?.let { array ->
        if (array.length() > 64) throw InvalidRequest("browsers has too many entries (max 64)")
        List(array.length()) { array.optString(it).take(256) }
    }

    val screenshot: String? = if (json.isNull("screenshotJpeg")) {
        null
    } else {
        json.optString("screenshotJpeg").ifBlank { null }
    }

    return DecideRequest(
        requestId = json.optString("requestId").take(128),
        episodeId = json.optString("episodeId").take(128),
        goal = goal,
        originalUtterance = json.optString("originalUtterance").take(4_096),
        today = today,
        installedApps = installedApps,
        browsers = browsers,
        step = step,
        screen = screen,
        screenshotJpeg = screenshot,
        history = history,
        notes = json.optString("notes").take(12_000),
        unchanged = json.optBoolean("unchanged", false),
        plan = parsePlanItem(json.optJSONObject("planItem")),
    )
}

/** Bounded, lenient: any structural problem flattens to "no plan", never an error. */
private fun parsePlanItem(json: org.json.JSONObject?): PlanItem? {
    if (json == null) return null
    val name = json.optString("name").trim().take(300)
    if (name.isEmpty()) return null
    val fieldsJson = json.optJSONObject("fields") ?: return null
    if (fieldsJson.length() > 24) return null
    val fields = LinkedHashMap<String, String>()
    for (key in fieldsJson.keys()) {
        val k = key.trim().take(64)
        val v = fieldsJson.optString(key).take(400)
        if (k.isNotEmpty() && v.isNotEmpty()) fields[k] = v
    }
    if (fields.isEmpty()) return null
    val total = json.optInt("total", 1).coerceIn(1, 100)
    val index = json.optInt("index", 0).coerceIn(0, total - 1)
    return PlanItem(name = name, fields = fields, index = index, total = total)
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
