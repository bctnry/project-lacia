package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The model answered: with its content, and the usage the provider reported when it does. */
data class ModelReply(
    val content: String,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
)

/**
 * The model behind the hosted loop. Deliberately the same interface the app uses
 * (one system prompt, one user message, an optional JPEG), so Phase 1's shared
 * core/llm client can drop in behind it.
 */
interface ModelClient {
    /** Returns the model's reply, or throws [ModelHttpError] / [ModelTransportError]. */
    fun complete(system: String, prompt: String, imageBase64: String?): ModelReply
}

/**
 * The model answered with an HTTP status error. No retry on the server side, the way
 * the in-app loop refuses to retry status errors: a retry hides a bad key or a bad
 * model id behind latency.
 */
class ModelHttpError(val status: Int, message: String) : RuntimeException(message)

/** The model did not answer at the transport level. The engine retries these. */
class ModelTransportError(cause: Throwable) : RuntimeException(cause)

/**
 * A non-streaming copy of the app's OpenAI-compatible request, interim until core/llm
 * is reachable without the Android packaging. The request shape, user agent and
 * temperature are carried over exactly as they are, because the request itself is part
 * of the policy parity this server exists to keep (Ollama's cloud, for instance, answers
 * an odd user agent with an HTML 403 instead of an API error).
 *
 * One deliberate deviation from the app client: streaming. The in-app loop only ever
 * accumulates the full text before parsing, so for the decide call the whole answer
 * arrives in one POST body. Non-streaming means the read timeout must cover the entire
 * completion rather than its first chunk, hence 180 s instead of the app's 60 s — the
 * deviation is recorded in HOSTED_LOOP_PLAN.md Appendix A.
 */
class OpenAiCompatibleModelClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val temperature: Double = 0.3,
) : ModelClient {

    private val endpoint: String = baseUrl.trimEnd('/') + "/chat/completions"

    override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply {
        val body = JSONObject()
            .put("model", model)
            .put("stream", false)
            .put("temperature", temperature)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", contentFor(prompt, imageBase64)),
                    ),
            )

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 180_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }

        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val error = connection.errorStream
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
                    .take(400)
                val hint = if (error.trimStart().startsWith("<")) {
                    " (an HTML page, so a proxy, VPN or captive portal answered instead of the endpoint)"
                } else {
                    ""
                }
                throw ModelHttpError(status, "LLM returned HTTP $status$hint: $error")
            }

            val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val choices = response.optJSONArray("choices")
            val content = choices?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
            // A 200 with an unreadable shape is a transport failure as far as the episode
            // is concerned: nothing came back that a retry cannot try to fix.
            if (content.isEmpty()) {
                throw ModelTransportError(IllegalStateException("model response had no content"))
            }
            val usage = response.optJSONObject("usage")
            return ModelReply(
                content = content,
                promptTokens = usage?.optIntOrNull("prompt_tokens"),
                completionTokens = usage?.optIntOrNull("completion_tokens"),
            )
        } catch (io: IOException) {
            throw ModelTransportError(io)
        } finally {
            connection.disconnect()
        }
    }

    /** Plain text, or the OpenAI multi-part shape when there is a picture — as in the app client. */
    private fun contentFor(prompt: String, imageBase64: String?): Any {
        if (imageBase64 == null) return prompt
        return JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", prompt))
            put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$imageBase64"),
                    ),
            )
        }
    }

    private companion object {
        /** Same string the app client sends, for the same reason: the edge behaves. */
        const val USER_AGENT = "Lacia/0.2.0 (Android)"
    }
}

private fun JSONObject.optIntOrNull(name: String): Int? =
    if (has(name) && !isNull(name)) optInt(name) else null
