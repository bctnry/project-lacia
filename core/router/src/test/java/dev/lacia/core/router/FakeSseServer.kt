package dev.lacia.core.router

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Minimal HTTP/1.1 server for tests, on `ServerSocket`.
 *
 * `com.sun.net.httpserver` is not on the Android classpath, so it cannot be used from an Android
 * module's unit tests even though those tests run on a normal JVM. `java.net.ServerSocket` is
 * available in both, which is why this exists.
 *
 * Handles exactly one connection: read the request, write the response, close. That is all a
 * streaming client test needs, and it avoids every question about request routing.
 */
internal class FakeSseServer(
    private val respond: (Request) -> Response,
) : AutoCloseable {

    data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    data class Response(
        val status: Int = 200,
        val body: String = "",
        val contentType: String = "text/event-stream",
    )

    private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val worker: Thread

    val port: Int get() = socket.localPort

    init {
        worker = thread(isDaemon = true, name = "fake-sse-server") { serveOnce() }
    }

    private fun serveOnce() {
        runCatching {
            socket.accept().use { client ->
                val input = client.getInputStream()
                val request = readRequest(input)
                val response = respond(request)
                val bytes = response.body.toByteArray(Charsets.UTF_8)

                val head = buildString {
                    append("HTTP/1.1 ${response.status} ${if (response.status == 200) "OK" else "Error"}\r\n")
                    append("Content-Type: ${response.contentType}\r\n")
                    append("Content-Length: ${bytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }

                client.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8))
                    write(bytes)
                    flush()
                }
            }
        }
    }

    private fun readRequest(input: InputStream): Request {
        val requestLine = readLine(input).orEmpty()
        val parts = requestLine.split(' ')
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            headers[line.substring(0, separator).trim().lowercase()] =
                line.substring(separator + 1).trim()
        }

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (length > 0) {
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(buffer, read, length - read)
                if (count < 0) break
                read += count
            }
            String(buffer, 0, read, Charsets.UTF_8)
        } else {
            ""
        }

        return Request(
            method = parts.getOrNull(0).orEmpty(),
            path = parts.getOrNull(1).orEmpty(),
            headers = headers,
            body = body,
        )
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (line.isEmpty()) null else line.toString()
            when (byte.toChar()) {
                '\n' -> return line.toString()
                '\r' -> Unit
                else -> line.append(byte.toChar())
            }
        }
    }

    override fun close() {
        runCatching { socket.close() }
        worker.join(1_000)
    }
}
