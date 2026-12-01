package dev.lacia.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * The decide endpoint over the JDK's built-in HTTP server: zero new dependencies, the
 * same choice the app's model client made for the same reasons. A hosted loop behind a
 * WebSocket (Phase 3) would revisit the transport; this v1 endpoint's only work is
 * auth, body validation, and handing the engine the request.
 */
class DecideServer(
    private val port: Int,
    private val token: String,
    private val engine: DecideEngine,
) {

    companion object {
        /** Stamped into every response; tests match it with the contract's "*" wildcard. */
        const val POLICY_VERSION = "interim-1"
    }

    fun start(): HttpServer = HttpServer.create(InetSocketAddress(port), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/v1/agent/decide", this@DecideServer::handleDecide)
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

    private fun handleDecide(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            // One device token, checked before anything else: an unauthenticated request
            // reads nothing from the body.
            if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                respondError(exchange, 401, "auth")
                return
            }
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val request = parseDecideRequest(body)
            val decided = engine.decide(request)
            val actions = org.json.JSONArray()
            decided.actions.forEach { actions.put(it.toJson()) }
            val response = JSONObject()
                .put("actions", actions)
                .put("policyVersion", POLICY_VERSION)
            // Omitted rather than null: org.json consumers read optString("rawReply") == ""
            // uniformly, and an explicit JSON null would surface to them as the string "null".
            decided.rawReply?.let { response.put("rawReply", it) }
            respond(exchange, 200, response)
        } catch (empty: InvalidRequest) {
            respondError(exchange, 400, "invalidRequest")
        } catch (unreachable: DecideError.ModelUnreachable) {
            respondError(exchange, 502, "modelUnreachable")
        } catch (modelError: DecideError.ModelError) {
            val body = JSONObject()
                .put("error", JSONObject().put("class", "modelError").put("hadImage", modelError.hadImage))
            respond(exchange, 502, body)
        } catch (throwable: Throwable) {
            // A bug, not a model condition: say so rather than reclassifying into an
            // error class that would make the client retry or distrust its key.
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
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
