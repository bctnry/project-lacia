package dev.lacia.core.router

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import dev.lacia.skills.Args
import dev.lacia.skills.ToolSchema
import java.util.UUID

/**
 * The phone agent's language model, reached through the hosted-loop server's gateway.
 *
 * Deliberately an [LlmClient]: the loop cannot tell the difference. It sends the prompt
 * it built (the same prose, screenshots included), the gateway forwards it to the
 * provider configured for this device — the user's vault credential, else the server
 * default — meters and logs every call, and answers with the raw completion. The server
 * holds the model keys; the phone holds a pairing token.
 *
 * Same failure classes as [OpenAiCompatibleClient], on purpose: an HTTP-status error
 * becomes IllegalStateException (the loop refuses to retry status errors and falls back
 * to text-only when one arrives with a screenshot attached), and transport trouble
 * becomes IOException (the loop's retryable class). No retries here either — the loop
 * owns them (3 attempts, 600 ms / 1 500 ms), so a hosted grind and a direct grind behave
 * identically from the loop's seat.
 *
 * One documented deviation from the in-app client: no streaming. The loop only ever
 * accumulates the full reply before parsing, and the gateway adds a hop, so the answer
 * arrives as one delta when the provider finishes. Chat and the router keep the in-app
 * provider, whose streaming protects time-to-first-word.
 */
class HostedLlmClient(
    gatewayUrl: String,
    private val authToken: String,
    /** The paired device's Layer A public key; envelopes turn on only when present. */
    private val layerAPublicRaw: ByteArray? = null,
    private val timeoutMs: Int = 90_000,
) : LlmClient {

    private val endpoint: String = gatewayUrl.trimEnd('/') + "/v1/gateway/completions"

    override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
        val last = request.messages.lastOrNull()
        val payload = JSONObject()
            .put("system", request.system)
            // The legacy single-prompt fields stay populated so a newer app still works
            // against an older gateway; the new fields carry the actual conversation.
            .put("prompt", last?.content.orEmpty())
            .putOpt("imageBase64", last?.imageJpeg?.let { image -> Base64.getEncoder().encodeToString(image) })
            .put(
                "messages",
                JSONArray().apply {
                    request.messages.forEach { message ->
                        val turn = JSONObject()
                            .put("role", if (message.role == ChatMessage.Role.USER) "user" else "assistant")
                            .put("content", message.content)
                        message.imageJpeg?.let { image ->
                            turn.put("imageBase64", Base64.getEncoder().encodeToString(image))
                        }
                        put(turn)
                    }
                },
            )
        request.temperature?.let { payload.put("temperature", it) }
        request.think?.let { payload.put("think", it) }
        if (request.tools.isNotEmpty()) {
            payload.put(
                "tools",
                JSONArray().apply {
                    request.tools.forEach { (name, schema) ->
                        put(
                            JSONObject()
                                .put("type", "function")
                                .put("function", JSONObject(schema.toJson(name))),
                        )
                    }
                },
            )
        }
        val requestId = UUID.randomUUID().toString()
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "Lacia/0.2.0 (Android)")
            setRequestProperty("X-Lacia-Request-Id", requestId)
            if (authToken.isNotBlank()) setRequestProperty("Authorization", "Bearer $authToken")
            if (layerAPublicRaw != null) setRequestProperty("X-Lacia-Envelope", "v1")
        }
        var contentKey: ByteArray? = null
        try {
            val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
            if (layerAPublicRaw == null) {
                connection.outputStream.use { it.write(payloadBytes) }
            } else {
                // Layer A (SERVER_API_DOC.md §4): hide the payload past the TLS terminator —
                // a fresh content key sealed to the pairing key, headers + one envelope body.
                contentKey = LayerCrypto.newContentKey()
                connection.setRequestProperty(
                    "X-Lacia-Key",
                    Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(LayerCrypto.sealContentKey(layerAPublicRaw, contentKey)),
                )
                connection.outputStream.use {
                    it.write(LayerCrypto.sealBody(contentKey, payloadBytes).toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            var responseText = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (contentKey != null && status in 200..299) {
                // A sealed call's 200 arrives as the same envelope under the same content key;
                // an error response stays typed and open, exactly as the doc's table wants it.
                responseText = try {
                    String(LayerCrypto.openBody(contentKey, responseText), Charsets.UTF_8)
                } catch (seal: Throwable) {
                    throw IOException("the layer A response failed to open", seal)
                }
            }
            if (status !in 200..299) {
                val hint = if (responseText.trimStart().startsWith("<")) {
                    " (an HTML page, so a proxy, VPN or captive portal answered instead of the gateway)"
                } else {
                    ""
                }
                throw IllegalStateException("gateway returned HTTP $status$hint: ${responseText.take(400)}")
            }
            val response = JSONObject(responseText)
            val content = response.optString("content")
            if (content.isNotEmpty()) emit(LlmDelta.Text(content))

            val calls = response.optJSONArray("toolCalls")
            if (calls != null && calls.length() > 0) {
                val first = calls.optJSONObject(0)
                val name = first?.optString("name").orEmpty()
                if (name.isNotEmpty()) {
                    emit(LlmDelta.ToolCall(name, Args(parseArguments(first.optString("arguments")))))
                }
            }
            if (content.isEmpty() && (calls == null || calls.length() == 0)) {
                throw IllegalStateException("gateway response had neither content nor a tool call")
            }
        } catch (io: IOException) {
            throw io
        } finally {
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun parseArguments(json: String): Map<String, Any?> {
        if (json.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            obj.keys().asSequence().associateWith { key ->
                if (obj.isNull(key)) null else obj.get(key)
            }
        }.getOrElse { emptyMap() }
    }
}
