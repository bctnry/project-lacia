package dev.lacia.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * The decide endpoint over the JDK's built-in HTTP server: zero new dependencies, the
 * same choice the app's model client made for the same reasons. A hosted loop behind a
 * WebSocket (Phase 3) would revisit the transport; this v1 endpoint's only work is
 * auth, body validation, handing the engine the request, and — when an episodes
 * directory is configured — recording the step verbatim (HOSTED_LOOP_PLAN.md §4).
 */
class DecideServer(
    private val port: Int,
    private val token: String,
    private val engine: DecideEngine,
    private val episodeLogger: EpisodeLogger? = null,
    private val modelDescription: String? = null,
    private val accounts: AccountsStore? = null,
) {

    companion object {
        /** Stamped into every response; tests match it with the contract's "*" wildcard. */
        const val POLICY_VERSION = "interim-1"
    }

    fun start(): HttpServer = HttpServer.create(InetSocketAddress(port), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/v1/agent/decide", this@DecideServer::handleDecide)
        createContext("/v1/pair", this@DecideServer::handlePair)
        createContext("/", this@DecideServer::handleRoot)
        start()
    }

    private fun handleRoot(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        respond(exchange, 200, JSONObject().put("ok", true).put("decide", "v1"))
    }

    /**
     * Bearer authentication on the agent API. One seeded static token (the personal
     * mode's device token, print-at-setup) or a store-backed device token with the
     * needed scope. Both may coexist: a personal instance that later adds accounts
     * keeps its seed working until it is revoked by omission.
     */
    private fun authenticate(bearer: String, scope: String): Boolean {
        if (token.isNotEmpty() && bearer == token) return true
        val store = accounts ?: return false
        return store.authenticateDeviceToken(bearer, scope) != null
    }

    private fun handleDecide(exchange: HttpExchange) {
        val handlerStart = System.nanoTime()
        var engineTrace: EngineTrace? = null
        var request: DecideRequest? = null
        try {
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            // Auth before anything else: an unauthenticated request reads nothing from the body.
            val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
            val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
            if (!authenticate(bearer, scope = "agent:decide")) {
                respondError(exchange, 401, "auth")
                return
            }
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val parsed = parseDecideRequest(body)
            request = parsed
            val decided = engine.decide(parsed) { engineTrace = it }
            val actions = org.json.JSONArray()
            decided.actions.forEach { actions.put(it.toJson()) }
            val response = JSONObject()
                .put("actions", actions)
                .put("policyVersion", POLICY_VERSION)
            // Omitted rather than null: org.json consumers read optString("rawReply") == ""
            // uniformly, and an explicit JSON null would surface to them as the string "null".
            decided.rawReply?.let { response.put("rawReply", it) }
            // The episode record precedes the response bytes: a client that has seen the
            // decision must also have its step recorded, with no scheduling luck involved.
            log(parsed, engineTrace, decided, outcome = "ok", detail = null, errorClass = null, handlerStart = handlerStart)
            respond(exchange, 200, response)
        } catch (bad: InvalidRequest) {
            // Not logged: a shape-invalid request carries nothing trustworthy to group by,
            // and its fix belongs to the client, not to an episode history.
            respondError(exchange, 400, "invalidRequest")
        } catch (unreachable: DecideError.ModelUnreachable) {
            log(request, engineTrace, null, outcome = "modelUnreachable", detail = engineTrace?.detail, errorClass = "modelUnreachable", handlerStart = handlerStart)
            respondError(exchange, 502, "modelUnreachable")
        } catch (modelError: DecideError.ModelError) {
            // The record precedes the response bytes, exactly like the success path.
            log(request, engineTrace, null, outcome = "modelError", detail = engineTrace?.detail, errorClass = "modelError", handlerStart = handlerStart)
            val body = JSONObject()
                .put("error", JSONObject().put("class", "modelError").put("hadImage", modelError.hadImage))
            respond(exchange, 502, body)
        } catch (throwable: Throwable) {
            // A bug, not a model condition: say so rather than reclassifying into an
            // error class that would make the client retry or distrust its key.
            log(request, engineTrace, null, outcome = "serverError", detail = throwable.message?.take(200), errorClass = "serverError", handlerStart = handlerStart)
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }

    /**
     * Device pairing (§5, Phase 2b): the dashboard-or-admin-issued code becomes a
     * device with its bearer. This endpoint is the accounts layer's only unauthenticated
     * surface, deliberately, and it answers only a POST.
     */
    private fun handlePair(exchange: HttpExchange) {
        try {
            val store = accounts
            if (store == null) {
                respondError(exchange, 404, "pairingDisabled")
                return
            }
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val json = runCatching { JSONObject(body) }.getOrNull()
            val code = json?.optString("code")?.trim().orEmpty()
            val name = json?.optString("name")?.trim().orEmpty()
            val platform = json?.optString("platform")?.trim().orEmpty().ifBlank { "android" }
            if (code.isEmpty() || name.isEmpty()) {
                respondError(exchange, 400, "invalidRequest")
                return
            }
            val grant = store.redeemPairingCode(code, name, platform)
            respond(
                exchange,
                200,
                JSONObject()
                    .put("deviceId", grant.deviceId)
                    .put("deviceToken", grant.deviceToken)
                    .put("scopes", JSONArray(grant.scopes)),
            )
        } catch (rejected: AccountsException) {
            respond(exchange, 403, JSONObject().put("error", JSONObject().put("class", "pairingRejected")))
        } catch (throwable: Throwable) {
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }

    private fun log(
        request: DecideRequest?,
        trace: EngineTrace?,
        decided: Decided?,
        outcome: String,
        detail: String?,
        errorClass: String?,
        handlerStart: Long,
    ) {
        val logger = episodeLogger ?: return
        val parsed = request ?: return
        try {
            val record = EpisodeStepRecord.build(
                request = parsed,
                trace = trace,
                decided = decided,
                outcome = outcome,
                detail = detail,
                totalMs = (System.nanoTime() - handlerStart) / 1_000_000,
                modelDescription = modelDescription,
                errorClass = errorClass,
            )
            logger.writeEpisodeStep(episodeId = parsed.episodeId, requestId = parsed.requestId, step = parsed.step, record = record)
        } catch (io: Throwable) {
            // Logging must never fail a decide call; the step already answered the user.
            System.err.println("episode logging failed: ${io.message}")
        }
    }

    private fun respondError(exchange: HttpExchange, status: Int, errorClass: String) {
        respond(exchange, status, JSONObject().put("error", JSONObject().put("class", errorClass)))
    }

    private fun respond(exchange: HttpExchange, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
