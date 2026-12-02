package dev.lacia.server

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Shared HTTP plumbing for the server-side tests. */
object TestHttp {

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    fun post(port: Int, path: String, body: String, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { builder.header("Authorization", "Bearer $it") }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun get(port: Int, path: String, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:$port$path"))
            .GET()
        token?.let { builder.header("Authorization", "Bearer $it") }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun errorClass(response: HttpResponse<String>): String =
        org.json.JSONObject(response.body()).getJSONObject("error").getString("class")
}
