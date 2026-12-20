package dev.lacia.server

import org.json.JSONObject

/**
 * The interim action parser: a model reply in, normalized wire actions out.
 *
 * Semantics mirror core/router's PhoneUseSkill.parseActions line for line, including:
 * every brace-delimited JSON object in the reply, in order; objects that are malformed
 * or carry no "action" are dropped; the first done/blocked ends the batch; the batch is
 * capped at the last four. This file is marked interim the same way InterimPrompt.kt is:
 * Phase 1 deletes it in favour of the shared core/agent parser, and the contract
 * fixtures here keep proving the shared one behaves the same.
 *
 * Field rules (contract spec, "Action objects"): "kind" and "raw" always; per-kind
 * fields as extracted; optional string fields are omitted when blank. Unknown kinds
 * pass the model's scalar fields through unchanged (nested values dropped), so a client
 * can execute an action this server does not know about; raw keeps the capped verbatim
 * object for debugging.
 */
class ActionsInterim {

    fun parseModelReply(text: String): Decided {
        val out = ArrayList<WireAction>()
        var depth = 0
        var start = -1
        for (index in text.indices) {
            val c = text[index]
            if (c == '{') {
                if (depth == 0) start = index
                depth++
            } else if (c == '}' && depth > 0) {
                depth--
                if (depth == 0 && start >= 0) {
                    toWire(text.substring(start, index + 1))?.let { out.add(it) }
                    start = -1
                }
            }
        }
        val terminal = out.indexOfFirst { it.kind == "done" || it.kind == "blocked" }
        val actions: List<WireAction> =
            if (terminal >= 0) out.subList(0, terminal + 1).takeLast(4) else out.takeLast(4)
        return if (actions.isEmpty()) Decided(emptyList(), rawReply = text)
        else Decided(actions, rawReply = null)
    }

    /** null when the object is malformed JSON or carries no "action" — dropped, like in-app. */
    private fun toWire(candidate: String): WireAction? {
        val start = candidate.indexOf('{')
        val end = candidate.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching { JSONObject(candidate.substring(start, end + 1)) }.getOrNull() ?: return null
        val kind = json.optString("action").lowercase().trim()
        if (kind.isEmpty()) return null

        val raw = candidate.substring(start, end + 1).replace('\n', ' ').take(160)
        val element = json.optString("element")
        val text = json.optString("text")
        val fields = LinkedHashMap<String, Any?>()
        fields["kind"] = kind

        when (kind) {
            "tap" -> {
                fields["x"] = json.optInt("x", json.optInt("x1", 0))
                fields["y"] = json.optInt("y", json.optInt("y1", 0))
                fields.putOrOmit("element", element)
            }
            "click" -> fields["element"] = element
            "long_press" -> {
                fields["x"] = json.optInt("x", json.optInt("x1", 0))
                fields["y"] = json.optInt("y", json.optInt("y1", 0))
                fields.putOrOmit("element", element)
            }
            "swipe" -> {
                fields["x1"] = json.optInt("x", json.optInt("x1", 0))
                fields["y1"] = json.optInt("y", json.optInt("y1", 0))
                fields["x2"] = json.optInt("x2", 0)
                fields["y2"] = json.optInt("y2", 0)
                fields["duration_ms"] = json.optInt("duration_ms", 300)
            }
            "type", "insert", "clipboard" -> fields["text"] = text
            "type_into" -> {
                fields["element"] = element
                fields["text"] = text
            }
            "set_slider" -> {
                fields["element"] = element
                fields["percent"] = json.optInt("percent", json.optInt("value", -1))
            }
            "scroll" -> {
                fields["element"] = element
                fields["direction"] = json.optString("direction")
            }
            "open" -> fields["app"] = json.optString("app")
            "open_url" -> fields["url"] = json.optString("url")
            "open_file" -> fields["name"] = json.optString("name")
            "read" -> fields["element"] = element
            "paste" -> {
                fields["x"] = json.optInt("x", json.optInt("x1", 0))
                fields["y"] = json.optInt("y", json.optInt("y1", 0))
                fields["text"] = text
            }
            "paste_clipboard" -> {
                fields["x"] = json.optInt("x", json.optInt("x1", 0))
                fields["y"] = json.optInt("y", json.optInt("y1", 0))
            }
            "set_date" -> {
                fields["month"] = json.optInt("month", -1)
                fields["day"] = json.optInt("day", -1)
                fields.putOrOmit("element", element)
            }
            "vlc_add" -> {
                fields["file"] = json.optString("file")
                fields["playlist"] = json.optString("playlist")
            }
            "alarm_set" -> {
                fields["hour"] = json.optInt("hour", -1)
                fields["minute"] = json.optInt("minute", -1)
                fields.putOrOmit("days", json.optString("days"))
                fields["vibrate"] = json.optBoolean("vibrate", false)
                fields.putOrOmit("ringtone", json.optString("ringtone"))
            }
            "wait" -> fields["ms"] = json.optInt("ms", 1200).coerceIn(200, 8_000)
            "note" -> fields["text"] = text
            "ask" -> {
                fields["reply"] = json.optString("reply")
                fields.putOrOmit("text", text)
            }
            "done" -> {
                fields["reply"] = json.optString("reply")
                fields.putOrOmit("proof", json.optString("proof"))
            }
            "blocked" -> fields["reply"] = json.optString("reply")
            else -> {
                // Unknown to the Action model: pass the model's own fields through so the
                // client can execute the action from the wire object alone (raw is capped
                // and may cut a long action in half). Strings, numbers, booleans and nested
                // JSON all pass; JSON null is dropped. raw keeps the (capped) verbatim
                // object for debugging, as documented in the spec.
                for (key in json.keys()) {
                    if (key == "action") continue
                    when (val v = json.opt(key)) {
                        is String -> fields[key] = v
                        is Boolean -> fields[key] = v
                        is Int -> fields[key] = v
                        is Long -> fields[key] = v
                        is Double -> fields[key] = v
                        is org.json.JSONObject, is org.json.JSONArray -> fields[key] = v
                        else -> Unit
                    }
                }
                fields["raw"] = raw
                return WireAction(kind, fields)
            }
        }
        json.optString("note").takeIf { it.isNotBlank() }?.let { fields["note"] = it }
        fields["raw"] = raw
        return WireAction(kind, fields)
    }

    private fun LinkedHashMap<String, Any?>.putOrOmit(name: String, value: String) {
        if (value.isNotBlank()) put(name, value)
    }
}
