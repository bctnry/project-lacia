package dev.lacia.server

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Shared HTTP plumbing for the server-side tests. */
object TestHttp {

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    fun post(port: Int, path: String, body: String, token: String? = null, cookie: String? = null, headers: Map<String, String> = emptyMap()): HttpResponse<String> =
        send(request(port, path, body, token, cookie, headers), bodyPublisher = HttpRequest.BodyPublishers.ofString(body))

    fun get(port: Int, path: String, token: String? = null, cookie: String? = null, headers: Map<String, String> = emptyMap()): HttpResponse<String> =
        send(request(port, path, body = null, token = token, cookie = cookie, headers = headers), bodyPublisher = HttpRequest.BodyPublishers.noBody())

    private fun request(port: Int, path: String, body: String?, token: String?, cookie: String?, headers: Map<String, String> = emptyMap()): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
        if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { builder.header("Authorization", "Bearer $it") }
        cookie?.let { builder.header("Cookie", "lacia_session=$it") }
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
    }

    private fun send(request: HttpRequest.Builder, bodyPublisher: HttpRequest.BodyPublisher): HttpResponse<String> =
        client.send(request.build(), HttpResponse.BodyHandlers.ofString())

    fun errorClass(response: HttpResponse<String>): String =
        org.json.JSONObject(response.body()).getJSONObject("error").getString("class")
}
