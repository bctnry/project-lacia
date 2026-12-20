package dev.lacia.core.router

import dev.lacia.skills.Args
import dev.lacia.skills.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to any server that implements OpenAI's `/chat/completions` with `stream: true`.
 *
 * That covers OpenAI, OpenRouter, Groq, Together, vLLM, llama.cpp's server and Ollama's
 * compatibility endpoint, which is the whole reason there is no provider-specific code here.
 *
 * No HTTP library: `HttpURLConnection` plus the SSE framing below is enough, and it keeps the
 * dependency list at zero for the piece most likely to need tuning.
 *
 * Two things this does *not* do, both deliberate:
 * - No retries. A retry loop hides the real problem (bad key, wrong model id) behind latency,
 *   and voice has no patience for it. Errors surface to the caller immediately.
 * - No conversation state. History is passed in by the caller, so one client can serve many
 *   conversations.
 */
/** Sent on every request. See the comment at its use site for why it is not optional. */
private const val USER_AGENT = "Lacia/0.2.0 (Android)"

class OpenAiCompatibleClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val temperature: Double = 0.3,
    private val timeoutMs: Int = 20_000,
) : LlmClient {

    private val endpoint: String = baseUrl.trimEnd('/') + "/chat/completions"

    override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            // Android's default user agent is "Dalvik/...", and Ollama's cloud edge answers it
            // with an HTML 403 while accepting the identical request from curl. Sending our own
            // name is both correct behaviour and the difference between working and not.
            setRequestProperty("User-Agent", USER_AGENT)
            // HttpURLConnection pools keep-alive sockets. When the far side (a local forwarder,
            // an idle cloud hop) drops them, a pooled write dies mid-handshake with "unexpected
            // end of stream" — the transport failure that cost whole tasks. A short-lived
            // connection costs one handshake and never reads a dead socket.
            setRequestProperty("Connection", "close")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }

        try {
            val body = buildRequestBody(request)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val status = connection.responseCode
            if (status !in 200..299) {
                val error = connection.errorStream
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
                    .take(400)
                // An HTML body is not an API error: something between the app and the endpoint
                // answered instead (a proxy, a VPN client, a captive portal). Saying so saves the
                // next person an hour of reading their own request code.
                val hint = if (error.trimStart().startsWith("<")) {
                    " (an HTML page, so a proxy, VPN or captive portal answered instead of the endpoint)"
                } else {
                    ""
                }
                // Header names identify who answered when the body is not the endpoint's own
                // error format. Cheap to include and it ends "which box sent this?" arguments.
                val headers = connection.headerFields
                    .filterKeys { it != null }
                    .entries
                    .joinToString("; ") { (name, values) -> "$name=${values.joinToString(",").take(80)}" }
                throw IllegalStateException("LLM returned HTTP $status$hint [$headers]: $error")
            }

            val toolCalls = ToolCallAccumulator()

            connection.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when (val event = SseFraming.parse(line)) {
                        null -> continue
                        SseFraming.Event.Done -> break
                        is SseFraming.Event.Data -> collectDelta(event.json, toolCalls)
                    }
                }
            }

            // Tool calls arrive as fragments across many events, so they are only complete once
            // the stream closes.
            toolCalls.build()?.let { emit(it) }
        } finally {
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun FlowCollector<LlmDelta>.collectDelta(
        json: String,
        toolCalls: ToolCallAccumulator,
    ) {
        val choices = JSONObject(json).optJSONArray("choices") ?: return
        if (choices.length() == 0) return

        val delta = choices.getJSONObject(0).optJSONObject("delta") ?: return

        delta.optString("content").takeIf { it.isNotEmpty() }?.let { emit(LlmDelta.Text(it)) }

        val calls = delta.optJSONArray("tool_calls") ?: return
        for (index in 0 until calls.length()) {
            val call = calls.getJSONObject(index)
            val function = call.optJSONObject("function") ?: continue
            toolCalls.add(
                index = call.optInt("index", index),
                name = function.optString("name").ifEmpty { null },
                argumentFragment = function.optString("arguments").ifEmpty { null },
            )
        }
    }

    private fun buildRequestBody(request: LlmRequest): String {
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", request.system))
            request.messages.forEach { message ->
                put(
                    JSONObject()
                        .put("role", message.role.name.lowercase())
                        .put("content", contentFor(message)),
                )
            }
        }

        val body = JSONObject()
            .put("model", model)
            .put("stream", true)
            // A call can pin its own temperature; strict parsing calls (planning, verification)
            // want 0, and the conversational loop keeps the constructor's value.
            .put("temperature", request.temperature ?: temperature)
            .put("messages", messages)
        request.think?.let { body.put("think", it) }

        if (request.tools.isNotEmpty()) {
            body.put("tools", toolsJson(request.tools))
        }

        return body.toString()
    }

    /**
     * Plain text, or the OpenAI multi-part shape when there is a picture.
     *
     * The image travels as a data URL inside the message rather than as a separate upload: the
     * whole request must stay one POST, because the phone agent has no storage to host files from.
     */
    private fun contentFor(message: ChatMessage): Any {
        val image = message.imageJpeg ?: return message.content
        val data = android.util.Base64.encodeToString(image, android.util.Base64.NO_WRAP)
        return JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", message.content))
            put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$data"),
                    ),
            )
        }
    }

    private fun toolsJson(tools: List<Pair<String, ToolSchema>>): JSONArray = JSONArray().apply {
        tools.forEach { (name, schema) ->
            // ToolSchema.toJson takes the function name as its argument; the skill name and the
            // tool name are intentionally the same string.
            put(
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject(schema.toJson(name))),
            )
        }
    }
}

/**
 * Server-sent events, as far as an LLM needs them: `data: {...}` lines and a `data: [DONE]`
 * terminator. Comments (`:`), event names and blank keep-alive lines are ignored.
 *
 * Split out and pure so it can be tested without a socket.
 */
internal object SseFraming {
    sealed interface Event {
        data class Data(val json: String) : Event
        data object Done : Event
    }

    fun parse(line: String): Event? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(":")) return null
        if (!trimmed.startsWith("data:")) return null

        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty()) return null
        if (payload == "[DONE]") return Event.Done

        return Event.Data(payload)
    }
}

/**
 * Rebuilds tool calls from streamed fragments.
 *
 * The wire format is genuinely awkward: each event carries `index`, an optional `name` (usually
 * only on the first fragment) and a slice of the JSON `arguments` string. Nothing is parseable
 * until the last slice arrives.
 */
internal class ToolCallAccumulator {

    private class PartialCall {
        var name: String? = null
        val arguments = StringBuilder()
    }

    private val calls = sortedMapOf<Int, PartialCall>()

    fun add(index: Int, name: String?, argumentFragment: String?) {
        val call = calls.getOrPut(index) { PartialCall() }
        if (name != null && call.name == null) call.name = name
        if (argumentFragment != null) call.arguments.append(argumentFragment)
    }

    /** First complete call, or null. Multi-call responses are rare in voice and not supported. */
    fun build(): LlmDelta.ToolCall? {
        val call = calls.values.firstOrNull() ?: return null
        val name = call.name ?: return null
        return LlmDelta.ToolCall(name, Args(parseArguments(call.arguments.toString())))
    }

    private fun parseArguments(json: String): Map<String, Any?> {
        if (json.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            // Android's JSONObject has no keySet(), unlike the reference org.json library.
            // keys() exists on both, so use that and stay portable.
            obj.keys().asSequence().associateWith { key ->
                if (obj.isNull(key)) null else obj.get(key)
            }
        }.getOrElse { emptyMap() }
    }
}
