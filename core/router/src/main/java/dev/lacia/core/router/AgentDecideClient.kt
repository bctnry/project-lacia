package dev.lacia.core.router

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID

/**
 * The decide-API client of SERVER_API_DOC.md §2 (contract: `contract/agent-decide/v1`): the
 * phone sends the structured observation, the server owns the prompt, the model call, the
 * parsing and the episode log, and answers with the next batch of actions.
 *
 * The type system carries the doc's mapping table so a Phase-1 loop can behave exactly as it
 * does against a direct provider:
 *
 * | class                   | meaning                                          | client class                    |
 * |-------------------------|--------------------------------------------------|---------------------------------|
 * | modelError (+hadImage)  | the provider answered with a status error        | [Decision.Failure.ModelError]   |
 * | modelUnreachable        | the server's own 3 attempts failed               | [Decision.Failure.ConnectionLost] |
 * | quota                   | the account's daily tier quota is used up        | [Decision.Failure.QuotaExhausted] |
 * | auth / forbidden        | token invalid or scope missing — re-pair, never retry | [Decision.Failure.NeedsRepair] |
 * | invalidRequest          | our payload failed shape validation              | [Decision.Failure.InvalidRequest] |
 * | serverError             | an unexpected server bug                         | [Decision.Failure.ServerError] |
 *
 * The client retries nothing itself; typed errors end here. A *transport* failure throws
 * [IOException] — the one thing an idempotent decide call is allowed to retry, since the
 * payload carries the full state and a requestId the server logs against. The call is sealed
 * under Layer A whenever a pairing key is present, same as the gateway.
 *
 * `Failure` extends [IllegalStateException] — the loop's "never retry a status error" class —
 * so an unhandled case fails the episode by the loop's existing rules.
 */
class AgentDecideClient(
    /** The deployment base, e.g. https://lacia.canton.graphics. */
    baseUrl: String,
    private val deviceToken: String,
    /** The paired device's Layer A public key; sealing turns on only when present. */
    private val layerAPublicRaw: ByteArray? = null,
    // The server's own model call waits up to 180 s per attempt (and retries transport
    // failures), so a 90 s client timeout turns a merely slow reasoning reply into a
    // dropped call: 39 of the 40 transport timeouts in the first hosted sweep were this.
    private val timeoutMs: Int = 240_000,
) {

    private val endpoint = baseUrl.trimEnd('/') + "/v1/agent/decide"

    /** A decide answer the caller can act on; batch semantics live with the caller. */
    data class Decision(
        val actions: JSONArray,
        val policyVersion: String,
        val rawReply: String,
    ) {
        /** A decide call that ends without actions, by the doc's typed classes. */
        sealed class Failure(val errorClass: String) :
            IllegalStateException(errorClass) {
            class ModelError(val hadImage: Boolean) : Failure("modelError")
            class ConnectionLost : Failure("modelUnreachable")
            class QuotaExhausted : Failure("quota")
            class NeedsRepair(val status: Int) : Failure("auth or forbidden ($status)")
            class InvalidRequest : Failure("invalidRequest")
            class ServerError : Failure("serverError")
        }

        companion object {
            fun failure(errorClass: String, status: Int, hadImage: Boolean): Failure = when (errorClass) {
                "modelError" -> Failure.ModelError(hadImage)
                "modelUnreachable" -> Failure.ConnectionLost()
                "quota" -> Failure.QuotaExhausted()
                "auth", "forbidden" -> Failure.NeedsRepair(status)
                "invalidRequest" -> Failure.InvalidRequest()
                else -> Failure.ServerError()
            }
        }
    }

    /** A typed decide call, throwing [Decision.Failure] per the mapping table. */
    fun decide(
        requestId: String,
        episodeId: String?,
        payload: JSONObject,
    ): Decision = try {
        decideRaw(requestId, episodeId, payload)
    } catch (typed: HostedServer.HostedServerException) {
        throw Decision.failure(
            typed.errorClass,
            typed.status,
            /* the engine's screenshot switch rides on the class, so parse the flag out of the body */
            parseHadImage(typed.body),
        )
    }

    /**
     * The raw decide call: every contract field passes through verbatim; the caller owns the
     * loop's caps (screen ≤ 200 000, history ≤ 240 lines, notes ≤ 12 000, installedApps ≤ 512).
     */
    fun decideRaw(
        requestId: String,
        episodeId: String?,
        payload: JSONObject,
    ): Decision {
        val body = payload
            .put("protocol", 1)
            .put("requestId", requestId.ifBlank { UUID.randomUUID().toString() })
        if (!episodeId.isNullOrBlank()) body.put("episodeId", episodeId)

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "Lacia/0.2.0 (Android)")
            setRequestProperty("Authorization", "Bearer $deviceToken")
            if (layerAPublicRaw != null) setRequestProperty("X-Lacia-Envelope", "v1")
        }
        var contentKey: ByteArray? = null
        try {
            val requestBytes = body.toString().toByteArray(Charsets.UTF_8)
            if (layerAPublicRaw == null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(requestBytes) }
            } else {
                contentKey = LayerCrypto.newContentKey()
                connection.setRequestProperty(
                    "X-Lacia-Key",
                    Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(LayerCrypto.sealContentKey(layerAPublicRaw, contentKey)),
                )
                connection.doOutput = true
                connection.outputStream.use {
                    it.write(LayerCrypto.sealBody(contentKey, requestBytes).toByteArray(Charsets.UTF_8))
                }
            }

            val status = connection.responseCode
            var responseText = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (contentKey != null && status in 200..299) {
                responseText = try {
                    String(LayerCrypto.openBody(contentKey, responseText), Charsets.UTF_8)
                } catch (seal: Throwable) {
                    throw IOException("the layer A response failed to open", seal)
                }
            }
            if (status !in 200..299) {
                throw HostedServer.HostedServerException(status, errorClass(responseText), responseText.take(400))
            }
            val json = JSONObject(responseText)
            return Decision(
                actions = json.optJSONArray("actions") ?: JSONArray(),
                policyVersion = json.optString("policyVersion"),
                // Omitted when the model reply parsed to actions; present (a string) exactly
                // when it did not — the loop's bad-reply accounting keys on this.
                rawReply = json.optString("rawReply", ""),
            )
        } finally {
            contentKey?.fill(0)
            connection.disconnect()
        }
    }

    /** `hadImage` rides inside modelError bodies; the screenshot flag is the loop's next move. */
    private fun parseHadImage(body: String): Boolean = runCatching {
        JSONObject(body).getJSONObject("error").optBoolean("hadImage", false)
    }.getOrDefault(false)

    private fun errorClass(body: String): String = runCatching {
        JSONObject(body).getJSONObject("error").getString("class")
    }.getOrDefault("unknownError")
}
